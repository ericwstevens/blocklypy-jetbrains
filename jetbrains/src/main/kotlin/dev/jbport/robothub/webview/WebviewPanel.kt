package dev.jbport.robothub.webview

import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefClient
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.ui.JBUI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import java.awt.BorderLayout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/** `vscode.getState()` storage, keyed by panel (or by a caller-chosen key that outlives one panel). */
object WebviewStateStore {
    private val states = ConcurrentHashMap<String, JsonElement>()
    fun get(key: String): JsonElement? = states[key]
    fun put(key: String, state: JsonElement?) {
        if (state == null || state is JsonNull) states.remove(key) else states[key] = state
    }
}

/**
 * Hosts one upstream webview bundle in JCEF, playing the role of VS Code's `WebviewPanel`/`WebviewView`:
 *
 *  - [postMessage]: host → page, delivered as a `window` `message` event (queued until the page has loaded,
 *    like VS Code does).
 *  - [onMessage]: page → host (`acquireVsCodeApi().postMessage`), called on the EDT.
 *  - `getState`/`setState` persisted in [WebviewStateStore] under [stateKey]; restored when the page reloads.
 *  - `--vscode-*` theme variables, re-applied on Look-and-Feel and editor-scheme changes.
 *
 * Pages load from `https://blocklypy.local/…`, answered from plugin resources by [WebviewRequestHandler]; other
 * http(s) requests are refused and main-frame navigations elsewhere open in the system browser.
 * When JCEF is unavailable ([JBCefApp.isSupported] is false) [component] is a readable fallback and messages are
 * dropped.
 *
 * Create on the EDT. Disposed with [parentDisposable].
 */
class WebviewPanel(
    val page: WebviewPage,
    parentDisposable: Disposable,
    val stateKey: String = UUID.randomUUID().toString(),
) : Disposable {
    private val log = logger<WebviewPanel>()
    private val panelId = UUID.randomUUID().toString()
    private val messageHandlers = CopyOnWriteArrayList<(JsonElement) -> Unit>()
    private val readyHandlers = CopyOnWriteArrayList<() -> Unit>()
    private val lock = Any()
    private val pendingScripts = ArrayList<String>()
    private var pageReady = false // guarded by lock
    @Volatile private var themeJson: String = ThemeBridge.themeJson(ThemeBridge.fromLookAndFeel(), page.background)
    @Volatile private var disposed = false

    private val resourceRequestHandler = object : CefResourceRequestHandlerAdapter() {
        override fun getResourceHandler(browser: CefBrowser?, frame: CefFrame?, request: CefRequest): CefResourceHandler {
            val url = request.url
            if (WebviewResources.panelIdOf(url) == panelId) {
                return BytesResourceHandler(pageHtml(), "text/html")
            }
            val path = WebviewResources.resourcePathFor(url)
            val bytes = path?.let { WebviewResources.readResource(it) }
            if (path == null || bytes == null) {
                log.info("Webview resource not found: $url")
                return BytesResourceHandler(ByteArray(0), "text/plain", 404)
            }
            return BytesResourceHandler(bytes, WebviewResources.mimeTypeFor(path))
        }
    }

    private val browser: JBCefBrowser?
    private val query: JBCefJSQuery?

    /** The Swing component to add to an editor tab or tool window. */
    val component: JComponent

    init {
        Disposer.register(parentDisposable, this)
        if (!JBCefApp.isSupported()) {
            browser = null
            query = null
            component = unsupportedComponent()
        } else {
            // Own client (disposed after the browser): the query pool lets JBCefJSQuery work even if the native
            // browser already exists when the query is created.
            val client = JBCefApp.getInstance().createClient()
            client.setProperty(JBCefClient.Properties.JS_QUERY_POOL_SIZE, 4)
            Disposer.register(this, client)
            val b = JBCefBrowser.createBuilder().setClient(client).setEnableOpenDevToolsMenuItem(true).build()
            Disposer.register(this, b)
            val q = JBCefJSQuery.create(b as JBCefBrowserBase)
            Disposer.register(this, q)
            q.addHandler { request ->
                handleRequest(request)
                null
            }
            b.jbCefClient.addRequestHandler(WebviewRequestHandler(), b.cefBrowser)
            browser = b
            query = q
            component = b.component
            b.loadURL(WebviewResources.panelUrl(panelId))
        }
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(LafManagerListener.TOPIC, LafManagerListener { refreshTheme() })
        connection.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { refreshTheme() })
    }

    val isJcefAvailable: Boolean get() = browser != null

    /** Last state the page saved with `setState`, or null. */
    val state: JsonElement? get() = WebviewStateStore.get(stateKey)

    /** Host → page, like VS Code's `webview.postMessage(message)`. Thread-safe. */
    fun postMessage(message: JsonElement) {
        runScript("window.__jbWebviewReceive(${WebviewHtml.scriptSafeJson(message.toString())});")
    }

    /**
     * Host → page with a JavaScript expression that evaluates to the message, for values JSON cannot carry
     * (`NaN` in Datalog rows). The caller must build [jsExpression] from trusted, script-safe parts.
     */
    fun postMessageScript(jsExpression: String) {
        runScript("window.__jbWebviewReceive($jsExpression);")
    }

    /** Host → page from a JSON text. */
    fun postMessage(json: String) = postMessage(Json.parseToJsonElement(json))

    /** Page → host messages (`acquireVsCodeApi().postMessage`). Handlers run on the EDT. */
    fun onMessage(handler: (JsonElement) -> Unit) {
        messageHandlers += handler
    }

    /**
     * Called on the EDT each time the page has loaded (DOMContentLoaded) and queued messages were delivered.
     * The pages' own `{command: 'webviewReady'}` messages arrive through [onMessage] as in VS Code.
     */
    fun onPageReady(handler: () -> Unit) {
        readyHandlers += handler
    }

    fun openDevTools() {
        browser?.openDevtools()
    }

    override fun dispose() {
        disposed = true
        messageHandlers.clear()
        readyHandlers.clear()
        synchronized(lock) { pendingScripts.clear() }
    }

    /** Re-reads the Look-and-Feel and pushes the variables to the page. Call on the EDT. */
    fun refreshTheme() {
        if (disposed) return
        themeJson = ThemeBridge.themeJson(ThemeBridge.fromLookAndFeel(), page.background)
        runScript("window.__jbWebviewTheme(${WebviewHtml.scriptSafeJson(themeJson)});")
    }

    private fun runScript(js: String) {
        val b = browser ?: return
        if (disposed) return
        // executeJavaScript only posts to the renderer, so calling it under the lock keeps message order.
        synchronized(lock) {
            if (pageReady) b.cefBrowser.executeJavaScript(js, b.cefBrowser.url, 0) else pendingScripts += js
        }
    }

    /** JBCefJSQuery callback (CEF thread). */
    private fun handleRequest(request: String) {
        if (disposed) return
        val envelope = try {
            Json.parseToJsonElement(request) as? JsonObject
        } catch (e: Exception) {
            log.warn("Malformed webview request: ${request.take(200)}", e)
            null
        } ?: return
        val payload = envelope["payload"] ?: JsonNull
        when ((envelope["kind"] as? JsonPrimitive)?.contentOrNull) {
            "message" -> onEdt { messageHandlers.forEach { h -> runCatching { h(payload) }.onFailure { log.warn(it) } } }
            "state" -> WebviewStateStore.put(stateKey, payload)
            "ready" -> {
                val b = browser ?: return
                synchronized(lock) {
                    pageReady = true
                    pendingScripts.forEach { b.cefBrowser.executeJavaScript(it, b.cefBrowser.url, 0) }
                    pendingScripts.clear()
                }
                onEdt { readyHandlers.forEach { h -> runCatching { h() }.onFailure { log.warn(it) } } }
            }
            else -> log.warn("Unknown webview request kind: ${request.take(200)}")
        }
    }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(
            { if (!disposed) action() },
            ModalityState.stateForComponent(component),
        )
    }

    /** The page HTML, generated per load so a reload picks up the saved state and current theme. */
    private fun pageHtml(): ByteArray {
        synchronized(lock) { pageReady = false } // a (re)load: queue messages until the shim reports ready
        val q = query ?: error("no JCEF")
        val html = WebviewHtml.buildPage(
            template = text(page.templateResource),
            nonce = WebviewHtml.newNonce(),
            defaultStylesCss = text(WebviewHtml.DEFAULT_STYLES_RESOURCE),
            shimJs = text(WebviewHtml.SHIM_RESOURCE),
            sendFunctionBody = q.inject("request"),
            stateJson = state?.toString(),
            themeJson = themeJson,
        )
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun text(resource: String): String =
        WebviewResources.readResource(resource)?.toString(Charsets.UTF_8)
            ?: error("Missing plugin resource $resource (run `npx webpack` in the repo root, then rebuild the plugin)")

    private fun unsupportedComponent(): JComponent {
        val label = JBLabel(
            "<html><div style='text-align:center'><b>This view needs the IDE's embedded browser (JCEF), " +
                "which is not available.</b><br><br>Use <i>Help | Find Action | Choose Boot Java Runtime for the IDE</i>, " +
                "pick a runtime that includes JCEF, and restart the IDE.</div></html>",
            SwingConstants.CENTER,
        )
        label.foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(16)
            add(label, BorderLayout.CENTER)
        }
    }

    /** Answers every request to the webview origin; refuses other http(s) requests. */
    private inner class WebviewRequestHandler : CefRequestHandlerAdapter() {
        override fun onBeforeBrowse(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest,
            userGesture: Boolean,
            isRedirect: Boolean,
        ): Boolean {
            val url = request.url ?: return true
            if (WebviewResources.isOwnOrigin(url) || url.startsWith("about:") || url.startsWith("data:") ||
                url.startsWith("blob:") || url.startsWith("devtools:")
            ) {
                return false
            }
            if (userGesture && (url.startsWith("https://") || url.startsWith("http://"))) BrowserUtil.browse(url)
            return true
        }

        override fun getResourceRequestHandler(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest,
            isNavigation: Boolean,
            isDownload: Boolean,
            requestInitiator: String?,
            disableDefaultHandling: BoolRef?,
        ): CefResourceRequestHandler? {
            val url = request.url ?: return null
            return when {
                WebviewResources.isOwnOrigin(url) -> resourceRequestHandler
                url.startsWith("http://") || url.startsWith("https://") -> BlockedRequestHandler
                else -> null
            }
        }
    }

    private object BlockedRequestHandler : CefResourceRequestHandlerAdapter() {
        override fun getResourceHandler(browser: CefBrowser?, frame: CefFrame?, request: CefRequest): CefResourceHandler =
            BytesResourceHandler(ByteArray(0), "text/plain", 403)
    }

    private class BytesResourceHandler(
        private val bytes: ByteArray,
        private val mimeType: String,
        private val status: Int = 200,
    ) : CefResourceHandlerAdapter() {
        private var offset = 0

        override fun processRequest(request: CefRequest, callback: CefCallback): Boolean {
            callback.Continue()
            return true
        }

        override fun getResponseHeaders(response: CefResponse, responseLength: IntRef, redirectUrl: StringRef?) {
            response.mimeType = mimeType
            response.status = status
            if (mimeType.startsWith("text/") || mimeType == "image/svg+xml" || mimeType == "application/json") {
                response.setHeaderByName("Content-Type", "$mimeType; charset=utf-8", true)
            }
            response.setHeaderByName("Cache-Control", "no-cache", true)
            responseLength.set(bytes.size)
        }

        override fun readResponse(dataOut: ByteArray, bytesToRead: Int, bytesRead: IntRef, callback: CefCallback?): Boolean {
            if (offset >= bytes.size) {
                bytesRead.set(0)
                return false
            }
            val n = minOf(bytesToRead, bytes.size - offset)
            System.arraycopy(bytes, offset, dataOut, 0, n)
            offset += n
            bytesRead.set(n)
            return true
        }
    }
}

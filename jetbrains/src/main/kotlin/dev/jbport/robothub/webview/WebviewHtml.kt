package dev.jbport.robothub.webview

import java.security.SecureRandom

/**
 * The four upstream webview pages. Each has an HTML template under `/webview/templates/` that mirrors what the
 * VS Code provider generates (see docs/webview-messages.md); [WebviewHtml.render] fills it in.
 */
enum class WebviewPage(val bundle: String, val background: WebviewBackground) {
    BLOCKLYPY("BlocklypyWebview", WebviewBackground.EDITOR),
    PYTHON_PREVIEW("PythonPreviewWebview", WebviewBackground.EDITOR),
    DATALOG("DatalogWebview", WebviewBackground.PANEL),
    AUTODETECT("AutoDetectWebview", WebviewBackground.EDITOR),
    ;

    val templateResource: String get() = "${WebviewResources.RESOURCE_ROOT}/templates/$bundle.html"
}

/** What VS Code paints behind a webview: the editor background for editor tabs, the panel color for views. */
enum class WebviewBackground { EDITOR, PANEL }

/** Pure HTML generation: template filling, URI rewriting and the head injection that installs the shim. */
object WebviewHtml {
    const val SHIM_RESOURCE = "${WebviewResources.RESOURCE_ROOT}/shim/vscode-api-shim.js"
    const val DEFAULT_STYLES_RESOURCE = "${WebviewResources.RESOURCE_ROOT}/shim/default-styles.css"

    private val PLACEHOLDER = Regex("""\{\{([^{}]+)}}""")
    private val HEAD_OPEN = Regex("""<head(\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val HTML_OPEN = Regex("""<html(\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private const val NONCE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val random = SecureRandom()

    /** Same shape as upstream `getNonce()` (src/views/utils.ts): 32 alphanumeric characters. */
    fun newNonce(): String = buildString(32) { repeat(32) { append(NONCE_CHARS[random.nextInt(NONCE_CHARS.length)]) } }

    /**
     * Fills `{{nonce}}`, `{{cspSource}}` and `{{uri:<relative path>}}` (the `asWebviewUri` equivalent).
     * Unknown placeholders are an error, so a template typo fails loudly in tests.
     */
    fun render(template: String, nonce: String): String = PLACEHOLDER.replace(template) { m ->
        val key = m.groupValues[1].trim()
        when {
            key == "nonce" -> nonce
            key == "cspSource" -> WebviewResources.CSP_SOURCE
            key.startsWith("uri:") -> WebviewResources.asWebviewUri(key.removePrefix("uri:").trim())
            else -> throw IllegalArgumentException("Unknown template placeholder {{$key}}")
        }
    }

    /** Relative paths referenced by `{{uri:…}}` in [template]. */
    fun referencedPaths(template: String): List<String> =
        PLACEHOLDER.findAll(template).map { it.groupValues[1].trim() }.filter { it.startsWith("uri:") }
            .map { it.removePrefix("uri:").trim() }.distinct().toList()

    /**
     * Inserts [injection] right after `<head>` (or `<html>`, or at the very start), so it runs before any page
     * script. That position is also before the page's CSP `<meta>`, which only governs content after it.
     */
    fun injectIntoHead(html: String, injection: String): String {
        HEAD_OPEN.find(html)?.let { return html.substring(0, it.range.last + 1) + injection + html.substring(it.range.last + 1) }
        HTML_OPEN.find(html)?.let {
            return html.substring(0, it.range.last + 1) + "<head>" + injection + "</head>" + html.substring(it.range.last + 1)
        }
        return injection + html
    }

    /**
     * The `<style>` + `<script>` block injected into every page: VS Code's default webview styles, the bootstrap
     * that hands the shim its host function, saved state and theme, and the shim itself.
     *
     * @param sendFunctionBody JS statements that forward the string variable `request` to the IDE
     *   (`JBCefJSQuery.inject("request")`).
     */
    fun headInjection(
        nonce: String,
        defaultStylesCss: String,
        shimJs: String,
        sendFunctionBody: String,
        stateJson: String?,
        themeJson: String,
    ): String {
        val state = stateJson?.let { scriptSafeJson(it) } ?: "undefined"
        val bootstrap = "window.__jbWebviewHost={send:function(request){$sendFunctionBody},state:$state,theme:${scriptSafeJson(themeJson)}};"
        return "\n<style id=\"_defaultStyles\">\n${defaultStylesCss.replace("</", "<\\/")}\n</style>\n" +
            "<script nonce=\"$nonce\">\n$bootstrap\n${shimJs.replace("</script", "<\\/script")}\n</script>\n"
    }

    /** Builds the final page: template filled in, shim injected. */
    fun buildPage(
        template: String,
        nonce: String,
        defaultStylesCss: String,
        shimJs: String,
        sendFunctionBody: String,
        stateJson: String?,
        themeJson: String,
    ): String = injectIntoHead(
        render(template, nonce),
        headInjection(nonce, defaultStylesCss, shimJs, sendFunctionBody, stateJson, themeJson),
    )

    /**
     * Makes a JSON text safe to embed in a `<script>` element or an `executeJavaScript` call: `<` becomes
     * `\u003c` (valid in JSON strings, and `<` never appears outside them), plus the two line separators.
     */
    fun scriptSafeJson(json: String): String =
        json.replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
}

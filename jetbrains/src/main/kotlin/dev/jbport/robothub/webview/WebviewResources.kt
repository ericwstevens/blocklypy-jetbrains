package dev.jbport.robothub.webview

import java.net.URI

/**
 * Where webview pages and their files live.
 *
 * Pages load from [ORIGIN] (`https://blocklypy.local`), a host that never reaches the network: every request
 * to it is answered by [WebviewRequestHandler] from plugin resources. Being https, it is a secure context, so
 * pages behave as in VS Code's `vscode-webview://` origin (workers, crypto, same-origin chunk loading).
 *
 * URL path → classpath resource: `/dist/webview/X.js` → `/webview/dist/webview/X.js`. Only [SERVED_PREFIXES]
 * are reachable. The Gradle task `copyWebviewAssets` copies `dist/webview`, `dist/codicons` and the
 * `asset/` files the pages use into `/webview/`.
 */
object WebviewResources {
    const val HOST = "blocklypy.local"
    const val ORIGIN = "https://$HOST"

    /** Value used for `webview.cspSource` in the page templates. */
    const val CSP_SOURCE = ORIGIN

    /** Classpath root of everything served. */
    const val RESOURCE_ROOT = "/webview"

    /** Path prefix under which each panel's generated HTML is served (see [WebviewPanel]). */
    const val PANEL_PREFIX = "/_panel/"

    val SERVED_PREFIXES = listOf("dist/webview/", "dist/codicons/", "asset/")

    /** The VS Code `webview.asWebviewUri(extensionUri/relativePath)` equivalent. */
    fun asWebviewUri(relativePath: String): String {
        val clean = normalize(relativePath) ?: throw IllegalArgumentException("Not a servable webview path: $relativePath")
        return "$ORIGIN/$clean"
    }

    fun panelUrl(panelId: String): String = "$ORIGIN$PANEL_PREFIX$panelId/index.html"

    /** Panel id of a page URL from [panelUrl], or null. */
    fun panelIdOf(url: String): String? {
        val path = pathOf(url) ?: return null
        if (!path.startsWith(PANEL_PREFIX)) return null
        return path.removePrefix(PANEL_PREFIX).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    /** True if [url] is on the webview origin (and must therefore be answered locally). */
    fun isOwnOrigin(url: String): Boolean = try {
        val u = URI(url)
        u.scheme.equals("https", true) && u.host.equals(HOST, true) && (u.port == -1 || u.port == 443)
    } catch (_: Exception) {
        false
    }

    /** Classpath resource for [url], or null if the URL is not a servable file (traversal, other origin, …). */
    fun resourcePathFor(url: String): String? {
        if (!isOwnOrigin(url)) return null
        val path = pathOf(url) ?: return null
        val clean = normalize(path.removePrefix("/")) ?: return null
        return "$RESOURCE_ROOT/$clean"
    }

    fun mimeTypeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json", "map" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "ttf" -> "font/ttf"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "wasm" -> "application/wasm"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    fun readResource(resourcePath: String): ByteArray? =
        WebviewResources::class.java.getResourceAsStream(resourcePath)?.use { it.readBytes() }

    private fun pathOf(url: String): String? = try {
        URI(url).rawPath?.let { java.net.URLDecoder.decode(it.replace("+", "%2B"), Charsets.UTF_8) }
    } catch (_: Exception) {
        null
    }

    /** Relative path under one of [SERVED_PREFIXES] with no `.`/`..`/empty segments, else null. */
    internal fun normalize(relativePath: String): String? {
        val p = relativePath.removePrefix("/")
        val segments = p.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it.contains('\\') }) return null
        return p.takeIf { candidate -> SERVED_PREFIXES.any { candidate.startsWith(it) } }
    }
}

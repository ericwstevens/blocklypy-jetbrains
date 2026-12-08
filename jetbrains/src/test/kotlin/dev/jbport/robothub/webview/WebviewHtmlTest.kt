package dev.jbport.robothub.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebviewHtmlTest {
    private fun template(page: WebviewPage) =
        WebviewResources.readResource(page.templateResource)?.toString(Charsets.UTF_8)
            ?: error("missing template ${page.templateResource}")

    @Test
    fun everyPageRendersAndOnlyReferencesBundledFiles() {
        for (page in WebviewPage.entries) {
            val t = template(page)
            val html = WebviewHtml.render(t, "NONCE123")
            assertFalse("$page has unfilled placeholders", html.contains("{{"))
            assertFalse("$page must not use file: or vscode-resource URIs", html.contains("file:") || html.contains("vscode-resource"))
            assertTrue("$page loads its bundle", html.contains("${WebviewResources.ORIGIN}/dist/webview/${page.bundle}.js"))
            for (path in WebviewHtml.referencedPaths(t)) {
                val resource = WebviewResources.resourcePathFor(WebviewResources.asWebviewUri(path))
                assertNotNull("$page: $path not servable", resource)
                assertNotNull("$page: $path not bundled (Gradle copyWebviewAssets)", WebviewResources.readResource(resource!!))
            }
        }
    }

    @Test
    fun nonceAndCspSourceAreFilledIn() {
        val html = WebviewHtml.render(template(WebviewPage.BLOCKLYPY), "abc")
        assertTrue(html.contains("script-src 'nonce-abc'"))
        assertTrue(html.contains("img-src https://blocklypy.local blob: data:"))
        assertTrue(html.contains("<script nonce=\"abc\" src=\"https://blocklypy.local/dist/webview/monaco-vendor.js\">"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownPlaceholderFails() {
        WebviewHtml.render("<p>{{cspSorce}}</p>", "n")
    }

    @Test
    fun shimIsInjectedFirstInHeadWithNonce() {
        val page = WebviewHtml.buildPage(
            template = template(WebviewPage.AUTODETECT),
            nonce = "N1",
            defaultStylesCss = "body{}",
            shimJs = "/*shim*/",
            sendFunctionBody = "window.cefQuery_1({request: request});",
            stateJson = """{"a":"</script>"}""",
            themeJson = """{"kind":"vscode-dark","vars":{}}""",
        )
        val head = page.indexOf("<head>")
        val shim = page.indexOf("<script nonce=\"N1\">")
        val csp = page.indexOf("Content-Security-Policy")
        val firstPageScript = page.indexOf("<script nonce=\"N1\" src=")
        assertTrue(head in 0 until shim)
        assertTrue("shim before CSP meta and page scripts", shim < csp && shim < firstPageScript)
        assertTrue(page.contains("send:function(request){window.cefQuery_1({request: request});}"))
        val esc = "\\u"
        assertTrue("state is script-safe", page.contains("state:{\"a\":\"${esc}003c/script>\"}"))
        assertTrue(page.contains("<style id=\"_defaultStyles\">"))
    }

    @Test
    fun injectWithoutHeadElement() {
        assertEquals("<html><head>X</head><body/></html>", WebviewHtml.injectIntoHead("<html><body/></html>", "X"))
        assertEquals("X<p/>", WebviewHtml.injectIntoHead("<p/>", "X"))
        assertEquals("<HEAD lang=\"en\">X</HEAD>", WebviewHtml.injectIntoHead("<HEAD lang=\"en\"></HEAD>", "X"))
    }

    @Test
    fun scriptSafeJsonEscapesTagsAndLineSeparators() {
        val esc = "\\u"
        assertEquals("{\"s\":\"${esc}003c/script>${esc}2028\"}", WebviewHtml.scriptSafeJson("{\"s\":\"</script>\u2028\"}"))
    }

    @Test
    fun nonceShape() {
        val n = WebviewHtml.newNonce()
        assertEquals(32, n.length)
        assertTrue(n.all { it.isLetterOrDigit() })
    }

    @Test
    fun urlMapping() {
        assertEquals("https://blocklypy.local/dist/webview/X.js", WebviewResources.asWebviewUri("dist/webview/X.js"))
        assertEquals("/webview/dist/codicons/codicon.ttf", WebviewResources.resourcePathFor("https://blocklypy.local/dist/codicons/codicon.ttf?v=1#x"))
        assertEquals("/webview/asset/a%20b.svg".replace("%20", " "), WebviewResources.resourcePathFor("https://blocklypy.local/asset/a%20b.svg"))
        // Only the served folders, no traversal, no other origins.
        assertNull(WebviewResources.resourcePathFor("https://blocklypy.local/dist/webview/../../META-INF/plugin.xml"))
        assertNull(WebviewResources.resourcePathFor("https://blocklypy.local/dist/webview/%2e%2e/x"))
        assertNull(WebviewResources.resourcePathFor("https://blocklypy.local/templates/BlocklypyWebview.html"))
        assertNull(WebviewResources.resourcePathFor("https://blocklypy.local/shim/vscode-api-shim.js"))
        assertNull(WebviewResources.resourcePathFor("https://example.com/dist/webview/X.js"))
        assertNull(WebviewResources.resourcePathFor("http://blocklypy.local/dist/webview/X.js"))
        assertTrue(WebviewResources.isOwnOrigin("https://BLOCKLYPY.local:443/a"))
        assertFalse(WebviewResources.isOwnOrigin("https://blocklypy.local.evil.com/a"))
    }

    @Test
    fun panelUrls() {
        val url = WebviewResources.panelUrl("p-1")
        assertEquals("https://blocklypy.local/_panel/p-1/index.html", url)
        assertEquals("p-1", WebviewResources.panelIdOf(url))
        assertNull(WebviewResources.panelIdOf("https://blocklypy.local/dist/webview/X.js"))
    }

    @Test
    fun mimeTypes() {
        assertEquals("text/javascript", WebviewResources.mimeTypeFor("a/b.js"))
        assertEquals("font/ttf", WebviewResources.mimeTypeFor("f6283f7ccaed1249d9eb.ttf"))
        assertEquals("image/svg+xml", WebviewResources.mimeTypeFor("logo.SVG"))
        assertEquals("image/jpeg", WebviewResources.mimeTypeFor("template-robot-sizing.jpg"))
    }

    @Test
    fun shimAndDefaultStylesAreBundled() {
        assertNotNull(WebviewResources.readResource(WebviewHtml.SHIM_RESOURCE))
        assertNotNull(WebviewResources.readResource(WebviewHtml.DEFAULT_STYLES_RESOURCE))
    }
}

package dev.jbport.robothub.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.io.File

class ThemeBridgeTest {
    private val light = ThemeColors.vscodeDefaults(dark = false)
    private val dark = ThemeColors.vscodeDefaults(dark = true)

    /** Every `--vscode-*` variable the upstream pages and bundles use (src/views) and the default stylesheet. */
    private fun usedVariables(): Set<String> {
        val root = System.getProperty("jbport.repo.root") ?: error("jbport.repo.root not set")
        val sources = File(root, "src/views").walkTopDown().filter { it.isFile && it.extension == "ts" } +
            File(root, "webview-shim").walkTopDown().filter { it.isFile && it.extension == "css" }
        val re = Regex("""--vscode-[A-Za-z0-9-]+""")
        return sources.flatMap { f -> re.findAll(f.readText()).map { it.value } }.toSet()
    }

    @Test
    fun coversEveryVariableTheBundlesUse() {
        val used = usedVariables()
        assertTrue("expected to find variables in src/views", used.size > 20)
        for (colors in listOf(light, dark)) {
            val missing = used - ThemeBridge.cssVariables(colors).keys
            assertTrue("missing --vscode-* variables: $missing", missing.isEmpty())
        }
    }

    @Test
    fun themeKindFollowsDarkness() {
        assertEquals("vscode-light", ThemeBridge.themeKind(light))
        assertEquals("vscode-dark", ThemeBridge.themeKind(dark))
        assertTrue(ThemeBridge.themeJson(dark, WebviewBackground.EDITOR).startsWith("""{"kind":"vscode-dark","vars":{"""))
    }

    @Test
    fun lightAndDarkDiffer() {
        val l = ThemeBridge.cssVariables(light)
        val d = ThemeBridge.cssVariables(dark)
        for (name in listOf("--vscode-foreground", "--vscode-editor-background", "--vscode-input-background")) {
            assertFalse(name, l[name] == d[name])
        }
    }

    @Test
    fun backgroundDependsOnHost() {
        val c = light.copy(panelBackground = Color(0x010203), editorBackground = Color(0x040506))
        assertEquals("#010203", ThemeBridge.cssVariables(c, WebviewBackground.PANEL)[ThemeBridge.BACKGROUND_VARIABLE])
        assertEquals("#040506", ThemeBridge.cssVariables(c, WebviewBackground.EDITOR)[ThemeBridge.BACKGROUND_VARIABLE])
    }

    @Test
    fun colorFormatting() {
        assertEquals("#0a0b0c", ThemeBridge.css(Color(10, 11, 12)))
        assertEquals("#0a0b0c80", ThemeBridge.css(Color(10, 11, 12, 128)))
        assertEquals("#ffffff", ThemeBridge.css(ThemeBridge.shade(Color.WHITE, 0.5)))
        assertEquals("#808080", ThemeBridge.css(ThemeBridge.shade(Color(255, 255, 255), -0.498)))
        assertEquals(102, ThemeBridge.withAlpha(Color.RED, 0.4).alpha)
    }

    @Test
    fun fontStacks() {
        val fallback = "sans-serif"
        assertEquals(fallback, ThemeBridge.fontStack(".AppleSystemUIFont", fallback))
        assertEquals(fallback, ThemeBridge.fontStack("", fallback))
        assertEquals("\"Inter\", sans-serif", ThemeBridge.fontStack("Inter", fallback))
        assertEquals("\"Evilx\", sans-serif", ThemeBridge.fontStack("Evil\";}x", fallback))
        val vars = ThemeBridge.cssVariables(light.copy(uiFontSize = 14, editorFontFamily = "JetBrains Mono", editorFontSize = 15))
        assertEquals("14px", vars["--vscode-font-size"])
        assertEquals("15px", vars["--vscode-editor-font-size"])
        assertTrue(vars.getValue("--vscode-editor-font-family").startsWith("\"JetBrains Mono\", "))
    }
}

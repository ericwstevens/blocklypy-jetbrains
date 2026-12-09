package dev.jbport.robothub.webview

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Color
import kotlin.math.roundToInt

/**
 * The IDE colors and fonts the webviews need, in IntelliJ terms. [ThemeBridge.cssVariables] turns this into the
 * `--vscode-*` variables. Pure data, so the mapping is unit-testable; [ThemeBridge.fromLookAndFeel] fills it in.
 */
data class ThemeColors(
    val dark: Boolean,
    val foreground: Color,
    val descriptionForeground: Color,
    val disabledForeground: Color,
    val panelBackground: Color,
    val editorBackground: Color,
    val editorForeground: Color,
    val inputBackground: Color,
    val inputForeground: Color,
    val inputBorder: Color,
    val inputPlaceholder: Color,
    val focusBorder: Color,
    val buttonBackground: Color,
    val buttonForeground: Color,
    val buttonSecondaryBackground: Color,
    val buttonSecondaryForeground: Color,
    val errorForeground: Color,
    val errorBackground: Color,
    val errorBorder: Color,
    val border: Color,
    val listHoverBackground: Color,
    val linkForeground: Color,
    val linkActiveForeground: Color,
    val preformatForeground: Color,
    val uiFontFamily: String,
    val uiFontSize: Int,
    val editorFontFamily: String,
    val editorFontSize: Int,
) {
    companion object {
        /** VS Code's Light+ / Dark+ values; used as fallbacks and in tests. */
        fun vscodeDefaults(dark: Boolean): ThemeColors = if (dark) {
            ThemeColors(
                dark = true, foreground = rgb(0xCCCCCC), descriptionForeground = rgb(0x9D9D9D),
                disabledForeground = rgb(0x8C8C8C), panelBackground = rgb(0x181818), editorBackground = rgb(0x1F1F1F),
                editorForeground = rgb(0xCCCCCC), inputBackground = rgb(0x313131), inputForeground = rgb(0xCCCCCC),
                inputBorder = rgb(0x3C3C3C), inputPlaceholder = rgb(0x989898), focusBorder = rgb(0x0078D4),
                buttonBackground = rgb(0x0078D4), buttonForeground = rgb(0xFFFFFF),
                buttonSecondaryBackground = rgb(0x313131), buttonSecondaryForeground = rgb(0xCCCCCC),
                errorForeground = rgb(0xF85149), errorBackground = rgb(0x5A1D1D), errorBorder = rgb(0xBE1100),
                border = rgb(0x2B2B2B), listHoverBackground = rgb(0x2A2D2E), linkForeground = rgb(0x4DAAFC),
                linkActiveForeground = rgb(0x4DAAFC), preformatForeground = rgb(0xD0D0D0),
                uiFontFamily = "", uiFontSize = 13, editorFontFamily = "Menlo", editorFontSize = 12,
            )
        } else {
            ThemeColors(
                dark = false, foreground = rgb(0x3B3B3B), descriptionForeground = rgb(0x717171),
                disabledForeground = rgb(0x8C8C8C), panelBackground = rgb(0xF8F8F8), editorBackground = rgb(0xFFFFFF),
                editorForeground = rgb(0x3B3B3B), inputBackground = rgb(0xFFFFFF), inputForeground = rgb(0x3B3B3B),
                inputBorder = rgb(0xCECECE), inputPlaceholder = rgb(0x767676), focusBorder = rgb(0x005FB8),
                buttonBackground = rgb(0x005FB8), buttonForeground = rgb(0xFFFFFF),
                buttonSecondaryBackground = rgb(0xE5E5E5), buttonSecondaryForeground = rgb(0x3B3B3B),
                errorForeground = rgb(0xF85149), errorBackground = rgb(0xF2DEDE), errorBorder = rgb(0xBE1100),
                border = rgb(0xE5E5E5), listHoverBackground = rgb(0xF2F2F2), linkForeground = rgb(0x005FB8),
                linkActiveForeground = rgb(0x005FB8), preformatForeground = rgb(0xA31515),
                uiFontFamily = "", uiFontSize = 13, editorFontFamily = "Menlo", editorFontSize = 12,
            )
        }

        private fun rgb(v: Int) = Color(v)
    }
}

/**
 * Maps the IntelliJ Look-and-Feel to the `--vscode-*` CSS variables the upstream pages use (every variable in
 * src/views — enforced by ThemeBridgeTest — plus those VS Code's default webview stylesheet uses).
 */
object ThemeBridge {
    const val BACKGROUND_VARIABLE = "--jb-webview-background"

    /** `vscode-dark` / `vscode-light`: the body class VS Code sets and the bundles read. */
    fun themeKind(colors: ThemeColors): String = if (colors.dark) "vscode-dark" else "vscode-light"

    fun cssVariables(c: ThemeColors, background: WebviewBackground = WebviewBackground.EDITOR): LinkedHashMap<String, String> {
        val v = LinkedHashMap<String, String>()
        fun put(name: String, color: Color) { v["--vscode-$name"] = css(color) }

        v["--vscode-font-family"] = fontStack(c.uiFontFamily, "-apple-system, BlinkMacSystemFont, \"Segoe UI\", system-ui, Ubuntu, sans-serif")
        v["--vscode-font-size"] = "${c.uiFontSize}px"
        v["--vscode-font-weight"] = "normal"
        val mono = fontStack(c.editorFontFamily, "Menlo, Monaco, Consolas, \"Droid Sans Mono\", \"Courier New\", monospace")
        v["--vscode-editor-font-family"] = mono
        v["--vscode-editor-font-size"] = "${c.editorFontSize}px"
        v["--vscode-editor-font-weight"] = "normal"
        v["--monaco-monospace-font"] = mono

        put("foreground", c.foreground)
        put("descriptionForeground", c.descriptionForeground)
        put("disabledForeground", c.disabledForeground)
        put("errorForeground", c.errorForeground)
        put("focusBorder", c.focusBorder)
        put("editor-background", c.editorBackground)
        put("editor-foreground", c.editorForeground)
        put("panel-background", c.panelBackground)
        put("sideBar-background", c.panelBackground)
        put("panel-border", c.border)
        put("widget-border", c.border)
        put("settings-headerForeground", c.foreground)

        put("input-background", c.inputBackground)
        put("input-foreground", c.inputForeground)
        put("input-border", c.inputBorder)
        put("input-placeholderForeground", c.inputPlaceholder)
        put("inputValidation-errorBackground", c.errorBackground)
        put("inputValidation-errorBorder", c.errorBorder)
        put("inputValidation-errorForeground", c.errorForeground)

        put("button-background", c.buttonBackground)
        put("button-foreground", c.buttonForeground)
        put("button-hoverBackground", shade(c.buttonBackground, if (c.dark) 0.12 else -0.10))
        put("button-secondaryBackground", c.buttonSecondaryBackground)
        put("button-secondaryForeground", c.buttonSecondaryForeground)
        put("button-secondaryHoverBackground", shade(c.buttonSecondaryBackground, if (c.dark) 0.08 else -0.06))

        put("keybindingLabel-background", withAlpha(Color(128, 128, 128), 0.17))
        put("keybindingLabel-foreground", c.foreground)
        put("keybindingLabel-border", withAlpha(c.border, 0.6))
        put("keybindingLabel-bottomBorder", c.border)

        put("list-hoverBackground", c.listHoverBackground)
        put("textLink-foreground", c.linkForeground)
        put("textLink-activeForeground", c.linkActiveForeground)
        put("textPreformat-foreground", c.preformatForeground)
        put("textPreformat-background", withAlpha(c.foreground, 0.1))
        put("textBlockQuote-background", withAlpha(c.foreground, 0.05))
        put("textBlockQuote-border", withAlpha(c.linkForeground, 0.5))
        put("textCodeBlock-background", withAlpha(c.foreground, 0.08))
        put("scrollbarSlider-background", withAlpha(Color(121, 121, 121), 0.4))
        put("scrollbarSlider-hoverBackground", withAlpha(Color(100, 100, 100), 0.7))
        put("scrollbarSlider-activeBackground", withAlpha(Color(191, 191, 191), 0.4))

        v[BACKGROUND_VARIABLE] = css(if (background == WebviewBackground.PANEL) c.panelBackground else c.editorBackground)
        return v
    }

    /** `{"kind": "vscode-dark", "vars": {...}}`, the argument of the shim's `__jbWebviewTheme`. */
    fun themeJson(c: ThemeColors, background: WebviewBackground): String = JsonObject(
        mapOf(
            "kind" to JsonPrimitive(themeKind(c)),
            "vars" to JsonObject(cssVariables(c, background).mapValues { JsonPrimitive(it.value) }),
        ),
    ).toString()

    /** `#rrggbb`, or `#rrggbbaa` when translucent. */
    fun css(color: Color): String {
        val rgb = String.format("#%02x%02x%02x", color.red, color.green, color.blue)
        return if (color.alpha == 255) rgb else rgb + String.format("%02x", color.alpha)
    }

    fun withAlpha(color: Color, alpha: Double): Color =
        Color(color.red, color.green, color.blue, (alpha.coerceIn(0.0, 1.0) * 255).roundToInt())

    /** Lightens (amount > 0, toward white) or darkens (amount < 0, toward black). */
    fun shade(color: Color, amount: Double): Color {
        fun ch(x: Int) = if (amount >= 0) (x + (255 - x) * amount).roundToInt() else (x * (1 + amount)).roundToInt()
        return Color(ch(color.red).coerceIn(0, 255), ch(color.green).coerceIn(0, 255), ch(color.blue).coerceIn(0, 255), color.alpha)
    }

    /**
     * CSS font-family list: the IDE font first (quoted), then [fallback]. Private macOS names such as
     * `.AppleSystemUIFont` are not usable from CSS and are skipped (the fallback starts with the system font).
     */
    fun fontStack(family: String, fallback: String): String {
        val f = family.trim()
        if (f.isEmpty() || f.startsWith(".") || f.equals("Dialog", true) || f.equals("SansSerif", true)) return fallback
        val quoted = "\"" + f.filter { it != '"' && it != '\\' && it != ';' && it != '{' && it != '}' && it >= ' ' } + "\""
        return "$quoted, $fallback"
    }

    /** Reads the current Look-and-Feel and editor color scheme. Call on the EDT. */
    fun fromLookAndFeel(): ThemeColors {
        val dark = !JBColor.isBright()
        val d = ThemeColors.vscodeDefaults(dark)
        val scheme = EditorColorsManager.getInstance().globalScheme
        val label = JBFont.label()
        val scale = JBUIScale.scale(1f).takeIf { it > 0f } ?: 1f
        fun named(key: String, fallback: Color): Color = JBColor.namedColor(key, fallback)
        return ThemeColors(
            dark = dark,
            foreground = UIUtil.getLabelForeground(),
            descriptionForeground = JBUI.CurrentTheme.ContextHelp.FOREGROUND,
            disabledForeground = UIUtil.getLabelDisabledForeground(),
            panelBackground = UIUtil.getPanelBackground(),
            editorBackground = scheme.defaultBackground,
            editorForeground = scheme.defaultForeground,
            inputBackground = named("TextField.background", d.inputBackground),
            inputForeground = named("TextField.foreground", d.inputForeground),
            inputBorder = named("Component.borderColor", d.inputBorder),
            inputPlaceholder = named("Label.disabledForeground", d.inputPlaceholder),
            focusBorder = JBUI.CurrentTheme.Focus.focusColor(),
            buttonBackground = named("Button.default.startBackground", d.buttonBackground),
            buttonForeground = named("Button.default.foreground", d.buttonForeground),
            buttonSecondaryBackground = named("Button.startBackground", d.buttonSecondaryBackground),
            buttonSecondaryForeground = named("Button.foreground", d.buttonSecondaryForeground),
            errorForeground = named("Label.errorForeground", d.errorForeground),
            errorBackground = JBUI.CurrentTheme.Validator.errorBackgroundColor(),
            errorBorder = JBUI.CurrentTheme.Validator.errorBorderColor(),
            border = JBColor.border(),
            listHoverBackground = JBUI.CurrentTheme.List.Hover.background(true),
            linkForeground = JBUI.CurrentTheme.Link.Foreground.ENABLED,
            linkActiveForeground = JBUI.CurrentTheme.Link.Foreground.HOVERED,
            preformatForeground = scheme.getAttributes(DefaultLanguageHighlighterColors.STRING)?.foregroundColor
                ?: d.preformatForeground,
            uiFontFamily = label.family,
            uiFontSize = (label.size2D / scale).roundToInt().coerceAtLeast(8),
            editorFontFamily = scheme.editorFontName,
            editorFontSize = scheme.editorFontSize,
        )
    }
}

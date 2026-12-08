package dev.jbport.robothub.webview

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import kotlin.math.cos
import kotlin.math.sin

/**
 * Debug-only "Open Webview Test Panel" (Tools menu): an editor tab that hosts any of the four upstream bundles
 * with fake host messages, to check the JCEF round trip and the theme mapping. Shown in internal mode
 * (`-Didea.is.internal=true`) or with `-Djbport.webview.testPanel=true` / `-Djbport.webview.test=true`
 * (both set by `runIde`); hidden otherwise.
 */
class OpenWebviewTestPanelAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null &&
            (ApplicationManager.getApplication().isInternal || isEnabledByProperty())
    }

    private fun isEnabledByProperty() =
        java.lang.Boolean.getBoolean("jbport.webview.testPanel") || java.lang.Boolean.getBoolean("jbport.webview.test")

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        OpenFileDescriptor(project, WebviewTestFile()).navigate(true)
    }
}

class WebviewTestFile : LightVirtualFile("Webview Test Panel") {
    init {
        isWritable = false
    }
}

class WebviewTestEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is WebviewTestFile
    override fun acceptRequiresReadAction() = false
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = WebviewTestEditor(file)
    override fun getEditorTypeId() = "robothub-webview-test"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class WebviewTestEditor(private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    private val root = JPanel(BorderLayout())
    private val pageCombo = ComboBox(WebviewPage.entries.toTypedArray())
    private val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
    private val status = JBLabel("No messages yet.")
    private var panel: WebviewPanel? = null
    private var demo: Disposable? = null

    init {
        val top = JPanel(BorderLayout())
        top.border = JBUI.Borders.empty(4)
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
        left.add(JBLabel("Bundle:"))
        left.add(pageCombo)
        left.add(JButton("DevTools").apply { addActionListener { panel?.openDevTools() } })
        top.add(left, BorderLayout.WEST)
        top.add(actions, BorderLayout.CENTER)
        status.border = JBUI.Borders.empty(4)
        root.add(top, BorderLayout.NORTH)
        root.add(status, BorderLayout.SOUTH)
        pageCombo.selectedItem = WebviewPage.DATALOG
        pageCombo.addActionListener { show(pageCombo.selectedItem as WebviewPage) }
        show(WebviewPage.DATALOG)
    }

    private fun show(page: WebviewPage) {
        demo?.let { Disposer.dispose(it) }
        panel?.let { root.remove(it.component) }
        actions.removeAll()
        val d = Disposer.newDisposable("webview test: $page")
        Disposer.register(this, d)
        demo = d
        val p = WebviewPanel(page, d)
        panel = p
        root.add(p.component, BorderLayout.CENTER)
        p.onMessage { msg -> status.text = "page → IDE: ${msg.toString().take(300)}" }
        p.onPageReady { status.text = "Page loaded (shim ready); saved state: ${p.state ?: "none"}" }
        when (page) {
            WebviewPage.DATALOG -> datalogDemo(p, d)
            WebviewPage.AUTODETECT -> p.onPageReady { p.postMessage(AUTODETECT_INIT) }
            WebviewPage.PYTHON_PREVIEW -> p.onMessage { if (it.command == "webviewReady") p.postMessage(cmd("setContent") { put("content", SAMPLE_SVG) }) }
            WebviewPage.BLOCKLYPY -> blocklypyDemo(p)
        }
        root.revalidate()
        root.repaint()
    }

    /** Mirrors DatalogView.setHeaders/addData fed by plotManager. */
    private fun datalogDemo(p: WebviewPanel, d: Disposable) {
        val cols = listOf("time", "yaw", "speed range:-100..100")
        val rows = ArrayList<List<Double>>()
        var t = 0
        fun headers(chartType: String?, toggle: Boolean) = cmd("setHeaders") {
            put("cols", JsonArray(cols.map { JsonPrimitive(it) }))
            put("rows", JsonArray(rows.map { r -> JsonArray(r.map { JsonPrimitive(it) }) }))
            // Upstream: undefined keeps the chart type (key omitted), null toggles line/bar.
            if (toggle) put("chartType", JsonNull) else if (chartType != null) put("chartType", chartType)
        }
        val timer = Timer(100) {
            val row = listOf(t * 100.0, 90 * sin(t / 10.0), 80 * cos(t / 7.0))
            rows += row
            if (rows.size > 200) rows.removeAt(0)
            t++
            p.postMessage(cmd("addData") { put("row", JsonArray(row.map { JsonPrimitive(it) })) })
        }
        Disposer.register(d) { timer.stop() }
        p.onPageReady {
            p.postMessage(headers(null, false))
            timer.start()
        }
        actions.add(JButton("Toggle line/bar").apply { addActionListener { p.postMessage(headers(null, true)) } })
        actions.add(JButton("Pause/resume").apply { addActionListener { if (timer.isRunning) timer.stop() else timer.start() } })
    }

    /** Mirrors BlocklypyViewerProvider.showViewAsync / setErrorLineAsync. */
    private fun blocklypyDemo(p: WebviewPanel) {
        fun show(view: String, content: String?) = p.postMessage(cmd("showView") {
            put("view", view)
            if (content != null) put("content", content)
        })
        p.onMessage { if (it.command == "webviewReady") show("preview", SAMPLE_SVG) }
        actions.add(JButton("Preview").apply { addActionListener { show("preview", SAMPLE_SVG) } })
        actions.add(JButton("Python").apply { addActionListener { show("pycode", SAMPLE_PY) } })
        actions.add(JButton("Pseudo").apply { addActionListener { show("pseudo", SAMPLE_PSEUDO) } })
        actions.add(JButton("Error on line 3").apply {
            addActionListener {
                show("pycode", SAMPLE_PY)
                p.postMessage(cmd("setErrorLine") { put("line", 2); put("message", "NameError: name 'hubb' is not defined") })
            }
        })
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent? = panel?.component
    override fun getName() = "Webview Test"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}

    private companion object {
        val JsonElement.command: String?
            get() = ((this as? JsonObject)?.get("command") as? JsonPrimitive)?.content

        fun cmd(command: String, body: JsonObjectBuilder.() -> Unit) =
            buildJsonObject { put("command", command); body() }

        val AUTODETECT_INIT = cmd("initialize") {
            put("hubType", "SPIKE Prime")
            put("wheelDiameter", 56)
            put("axleTrack", 112)
            put("wheelPorts", "AB")
            put("devices", buildJsonArray {
                add(buildJsonObject { put("port", "A"); put("description", "Medium Angular Motor") })
                add(buildJsonObject { put("port", "B"); put("description", "Medium Angular Motor") })
                add(buildJsonObject { put("port", "C"); put("description", "Color Sensor") })
            })
        }

        const val SAMPLE_SVG = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 220 120"><g font-family="sans-serif" font-size="12">""" +
            """<rect x="10" y="40" width="70" height="30" rx="6" fill="#7EB26D"/><text x="45" y="59" text-anchor="middle">main.py</text>""" +
            """<rect x="140" y="10" width="70" height="30" rx="6" fill="#6ED0E0"/><text x="175" y="29" text-anchor="middle">drive.py</text>""" +
            """<rect x="140" y="70" width="70" height="30" rx="6" fill="#EAB839"/><text x="175" y="89" text-anchor="middle">arm.py</text>""" +
            """<path d="M80 55 L140 25 M80 55 L140 85" stroke="#777" stroke-width="2"/></g></svg>"""

        const val SAMPLE_PY = "from pybricks.hubs import PrimeHub\n\nhub = hubb.PrimeHub()\nprint(\"plot: yaw:\", hub.imu.heading())\n"
        const val SAMPLE_PSEUDO = "when program starts\n  set yaw to heading\n  print yaw\n"
    }
}

package dev.jbport.robothub.lego

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.jcef.JBCefApp
import com.intellij.util.ui.JBUI
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.ConvertResult
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.webview.WebviewPage
import dev.jbport.robothub.webview.WebviewPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jdom.Element
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.util.Base64
import javax.swing.JComponent
import javax.swing.JPanel

/** Opens LEGO project files in [LegoViewerEditor] instead of the "binary file" placeholder. */
class LegoViewerEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = LegoProjectFileType.isLegoFile(file)
    override fun acceptRequiresReadAction() = false
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = LegoViewerEditor(project, file)
    override fun getEditorTypeId() = EDITOR_TYPE_ID
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR

    override fun readState(sourceElement: Element, project: Project, file: Lazy<VirtualFile?>): FileEditorState =
        LegoViewerState(sourceElement.getAttributeValue(VIEW_ATTRIBUTE))

    override fun writeState(state: FileEditorState, project: Project, targetElement: Element) {
        (state as? LegoViewerState)?.view?.let { targetElement.setAttribute(VIEW_ATTRIBUTE, it) }
    }

    private companion object {
        const val EDITOR_TYPE_ID = "robothub-lego-viewer"
        const val VIEW_ATTRIBUTE = "view"
    }
}

/** The selected view, restored when the file is reopened. */
data class LegoViewerState(val view: String?) : FileEditorState {
    override fun canBeMergedWith(otherState: FileEditorState, level: FileEditorStateLevel) = otherState is LegoViewerState
}

/**
 * Upstream `BlocklypyViewerProvider` as a file editor: bridge `convert` off the EDT, then `showView` messages to
 * the unchanged `BlocklypyWebview` page; views are switched from the toolbar above it. Reloads (debounced) when
 * the file changes on disk. Without JCEF the Python code is shown in a read-only editor instead.
 */
class LegoViewerEditor(private val project: Project, private val file: VirtualFile) : UserDataHolderBase(), FileEditor {
    private val log = logger<LegoViewerEditor>()
    val model = LegoViewerModel()
    private val scope = LegoViewsService.getInstance(project).editorScope()
    private val root = Root()
    private val toolbar: ActionToolbar
    private val webview: WebviewPanel?
    private val fallbackEditor: Editor?
    private val reloader = Debouncer(scope, RELOAD_DEBOUNCE_MS) { convert() }

    init {
        Disposer.register(this) { scope.cancel() }
        val group = ActionManager.getInstance().getAction(TOOLBAR_GROUP) as ActionGroup
        toolbar = ActionManager.getInstance().createActionToolbar("LegoViewer", group, true)
        toolbar.targetComponent = root
        toolbar.component.border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.Editor.BORDER_COLOR)
        root.add(toolbar.component, BorderLayout.NORTH)

        if (JBCefApp.isSupported()) {
            val panel = WebviewPanel(WebviewPage.BLOCKLYPY, this, stateKey = "lego-viewer:${file.url}")
            panel.onMessage { msg ->
                // The page (re)loaded: show the current state again (upstream waits for webviewReady too).
                if (((msg as? JsonObject)?.get("command") as? JsonPrimitive)?.content == "webviewReady") post(model.current())
            }
            webview = panel
            fallbackEditor = null
            root.add(panel.component, BorderLayout.CENTER)
        } else {
            webview = null
            val doc = EditorFactory.getInstance().createDocument("# Converting ${file.name}…\n")
            val pyType = FileTypeManager.getInstance().getFileTypeByExtension("py")
            val editor = EditorFactory.getInstance().createEditor(doc, project, pyType, true)
            Disposer.register(this) { EditorFactory.getInstance().releaseEditor(editor) }
            fallbackEditor = editor
            root.add(editor.component, BorderLayout.CENTER)
        }

        val connection = project.messageBus.connect(this)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { it is VFileContentChangeEvent && it.file == file }) reloader.request()
            }
        })
        reloader.request(immediate = true)
    }

    /** Shows [view] (toolbar toggles). */
    fun select(view: String) {
        model.select(view)?.let { post(it) }
    }

    fun rotate(forward: Boolean) {
        model.rotate(forward)?.let { post(it) }
    }

    private suspend fun convert() {
        val message = try {
            val api = BridgeService.getInstance().api()
            val local = file.isInLocalFileSystem
            val bytes = if (local) null else withContext(Dispatchers.IO) { file.contentsToByteArray() }
            val path = if (local) file.toNioPath().toString() else file.path
            model.converted(api.convert(path, bytes?.let { Base64.getEncoder().encodeToString(it) }))
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            log.info("convert ${file.path} failed: $e")
            model.failed(file.name, e.message ?: e.toString())
        }
        post(message)
        withContext(Dispatchers.EDT) { // default modality: the fallback editor needs a write action
            toolbar.updateActionsAsync()
            fallbackEditor?.let { showInFallback(it, model.result) }
        }
    }

    private fun post(message: LegoViewerModel.ShowView) {
        webview?.postMessage(message.toJson())
    }

    private fun showInFallback(editor: Editor, result: ConvertResult?) {
        val text = result?.pycode ?: "# ${model.error ?: "No Python code for ${file.name}"}\n"
        ApplicationManager.getApplication().runWriteAction {
            editor.document.setText(StringUtil.convertLineSeparators(text))
        }
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent? = webview?.component ?: fallbackEditor?.contentComponent
    override fun getName() = "LEGO Viewer"
    override fun getFile(): VirtualFile = file
    override fun getState(level: FileEditorStateLevel): FileEditorState =
        LegoViewerState(model.view.takeIf { it in LegoViews.ORDER } ?: model.preferredView)

    override fun setState(state: FileEditorState) {
        val view = (state as? LegoViewerState)?.view ?: return
        if (model.result == null) model.preferredView = view else select(view)
    }

    override fun isModified() = false
    override fun isValid() = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}

    /** Lets the toolbar actions (and Find Action while the page has focus) find this editor. */
    private inner class Root : JPanel(BorderLayout()), UiDataProvider {
        override fun uiDataSnapshot(sink: DataSink) {
            sink[KEY] = this@LegoViewerEditor
            sink[CommonDataKeys.VIRTUAL_FILE] = file
        }
    }

    companion object {
        val KEY: DataKey<LegoViewerEditor> = DataKey.create("robothub.legoViewerEditor")
        const val TOOLBAR_GROUP = "dev.jbport.robothub.LegoViewerToolbar"
        private const val RELOAD_DEBOUNCE_MS = 300L
    }
}

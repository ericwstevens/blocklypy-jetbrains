package dev.jbport.robothub.preview

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.testFramework.LightVirtualFile
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.lego.Debouncer
import dev.jbport.robothub.lego.LegoViewsService
import dev.jbport.robothub.run.UnsavedDocuments
import dev.jbport.robothub.webview.WebviewPage
import dev.jbport.robothub.webview.WebviewPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.SwingConstants

/** The tab "Graph: main.py" for the Python file at [sourcePath] (upstream `PythonPreviewProvider.encodeUri`). */
class PythonPreviewFile(val sourcePath: String) :
    LightVirtualFile("Graph: ${sourcePath.substringAfterLast('/')}", PlainTextFileType.INSTANCE, "") {
    init {
        isWritable = false
    }
}

/** One preview file per source file, so the action focuses an existing graph tab. */
@Service(Service.Level.PROJECT)
class PythonPreviewFiles {
    private val files = ConcurrentHashMap<String, PythonPreviewFile>()
    fun fileFor(sourcePath: String): PythonPreviewFile = files.computeIfAbsent(sourcePath) { PythonPreviewFile(it) }

    companion object {
        fun getInstance(project: Project): PythonPreviewFiles = project.service()
    }
}

/**
 * "Show Hub Program Dependency Graph" (upstream `showPythonPreview`): opens the import graph of the current
 * `.py` file beside it.
 */
class ShowDependencyGraphAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && isPython(e.getData(CommonDataKeys.VIRTUAL_FILE))
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val source = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { isPython(it) } ?: return
        val preview = PythonPreviewFiles.getInstance(project).fileFor(source.path)
        if (FileEditorManager.getInstance(project).isFileOpen(preview)) {
            OpenFileDescriptor(project, preview).navigate(true)
        } else {
            // Beside the source editor, like upstream's `ViewColumn.Beside`.
            val window = FileEditorManagerEx.getInstanceEx(project).currentWindow
            if (window?.split(SwingConstants.VERTICAL, true, preview, true) == null) OpenFileDescriptor(project, preview).navigate(true)
        }
    }

    private fun isPython(file: VirtualFile?) =
        file != null && file.isInLocalFileSystem && !file.isDirectory && file.extension.equals("py", ignoreCase = true)
}

class PythonPreviewEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is PythonPreviewFile
    override fun acceptRequiresReadAction() = false
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = PythonPreviewEditor(project, file as PythonPreviewFile)
    override fun getEditorTypeId() = "robothub-python-preview"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * Upstream `PythonPreviewProvider`: bridge `analyzeImports` (with unsaved buffers) → `setContent` SVG. Re-runs,
 * debounced, when any module of the graph is edited or changes on disk; keeps the last graph when parsing fails.
 */
class PythonPreviewEditor(private val project: Project, private val file: PythonPreviewFile) : UserDataHolderBase(), FileEditor {
    private val log = logger<PythonPreviewEditor>()
    private val scope = LegoViewsService.getInstance(project).editorScope()
    private val panel = WebviewPanel(WebviewPage.PYTHON_PREVIEW, this, stateKey = "python-preview:${file.sourcePath}")
    private val source = FileUtil.toSystemIndependentName(file.sourcePath)
    @Volatile private var watched: Set<String> = setOf(source)
    @Volatile private var svg: String? = null
    private val refresher = Debouncer(scope, REFRESH_DEBOUNCE_MS) { refresh() }

    init {
        Disposer.register(this) { scope.cancel() }
        panel.onMessage { msg ->
            if (((msg as? JsonObject)?.get("command") as? JsonPrimitive)?.content == "webviewReady") svg?.let { post(it) }
        }
        val connection = project.messageBus.connect(this)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val w = watched
                if (events.any { it.path in w }) refresher.request()
            }
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val f = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (f.path in watched) refresher.request()
            }
        }, this)
        refresher.request(immediate = true)
    }

    private suspend fun refresh() {
        val documents = readAction { UnsavedDocuments.python(project, Path.of(file.sourcePath)) }
        val graph = try {
            BridgeService.getInstance().api().analyzeImports(file.sourcePath, documents)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            // ConvertError (syntax error while typing), FileNotFound, bridge down: keep the old graph (upstream).
            log.info("analyzeImports ${file.sourcePath} failed: $e")
            return
        }
        watched = graph.modules.mapTo(hashSetOf(source)) { FileUtil.toSystemIndependentName(it.path) }
        svg = graph.svg
        post(graph.svg)
    }

    private fun post(content: String) {
        panel.postMessage(buildJsonObject { put("command", "setContent"); put("content", content) })
    }

    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.component
    override fun getName() = "Dependency Graph"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}

    private companion object {
        const val REFRESH_DEBOUNCE_MS = 500L
    }
}

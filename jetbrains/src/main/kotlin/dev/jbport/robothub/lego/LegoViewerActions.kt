package dev.jbport.robothub.lego

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.RpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Base64

private fun AnActionEvent.legoViewer(): LegoViewerEditor? =
    getData(LegoViewerEditor.KEY) ?: getData(PlatformCoreDataKeys.FILE_EDITOR) as? LegoViewerEditor

/** Toolbar toggle for one view (upstream `displayPreview` / `displayPseudo` / `displayPycode` / `displayGraph`). */
abstract class ShowLegoViewAction(private val view: String) : DumbAwareToggleAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        val editor = e.legoViewer()
        e.presentation.isVisible = editor != null
        e.presentation.isEnabled = editor?.model?.hasContent(view) == true
    }

    override fun isSelected(e: AnActionEvent) = e.legoViewer()?.model?.view == view

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (state) e.legoViewer()?.select(view)
    }
}

class ShowLegoPreviewAction : ShowLegoViewAction(LegoViews.PREVIEW)
class ShowLegoPseudoAction : ShowLegoViewAction(LegoViews.PSEUDO)
class ShowLegoPycodeAction : ShowLegoViewAction(LegoViews.PYCODE)
class ShowLegoGraphAction : ShowLegoViewAction(LegoViews.GRAPH)

/** Upstream `displayNextView` / `displayPreviousView`. */
abstract class RotateLegoViewAction(private val forward: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val editor = e.legoViewer()
        e.presentation.isVisible = editor != null
        e.presentation.isEnabled = editor?.model?.result != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.legoViewer()?.rotate(forward)
    }
}

class NextLegoViewAction : RotateLegoViewAction(true)
class PreviousLegoViewAction : RotateLegoViewAction(false)

/**
 * "Convert to Python": writes the converted code to `<name>.py` next to the LEGO file (asks before overwriting),
 * as one undoable command, and opens it.
 */
class ConvertToPythonAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && LegoProjectFileType.isLegoFile(targetFile(e))
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = targetFile(e)?.takeIf { LegoProjectFileType.isLegoFile(it) } ?: return
        val cached = e.legoViewer()?.takeIf { it.file == file }?.model?.result?.pycode
        LegoViewsService.getInstance(project).cs.launch {
            try {
                val pycode = cached ?: withBackgroundProgress(project, "Converting ${file.name} to Python") {
                    val api = BridgeService.getInstance().api()
                    val local = file.isInLocalFileSystem
                    val bytes = if (local) null else withContext(Dispatchers.IO) { file.contentsToByteArray() }
                    api.convert(if (local) file.toNioPath().toString() else file.path, bytes?.let { Base64.getEncoder().encodeToString(it) }).pycode
                }
                if (pycode == null) {
                    notify(project, "${file.name} has no Python code to convert.", NotificationType.WARNING)
                    return@launch
                }
                withContext(Dispatchers.EDT) { writeAndOpen(project, file, pycode) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                notify(project, "Could not convert ${file.name}: ${e.message}", NotificationType.ERROR)
            }
        }
    }

    private fun writeAndOpen(project: Project, source: VirtualFile, pycode: String) {
        val dir = source.parent ?: return
        val name = source.nameWithoutExtension + ".py"
        val existing = dir.findChild(name)
        if (existing != null && Messages.showYesNoDialog(
                project, "$name already exists. Overwrite it with the Python code from ${source.name}?",
                "Convert to Python", "Overwrite", "Cancel", Messages.getQuestionIcon(),
            ) != Messages.YES
        ) return
        val target = try {
            WriteCommandAction.writeCommandAction(project).withName("Convert ${source.name} to Python")
                .compute<VirtualFile, IOException> {
                    val f = existing ?: dir.createChildData(this, name)
                    val doc = FileDocumentManager.getInstance().getDocument(f) ?: throw IOException("$name is not a text file")
                    doc.setText(StringUtil.convertLineSeparators(pycode))
                    FileDocumentManager.getInstance().saveDocument(doc)
                    f
                }
        } catch (e: IOException) {
            notify(project, "Could not write $name: ${e.message}", NotificationType.ERROR)
            return
        }
        OpenFileDescriptor(project, target).navigate(true)
    }

    private fun targetFile(e: AnActionEvent): VirtualFile? =
        e.legoViewer()?.file ?: e.getData(CommonDataKeys.VIRTUAL_FILE)

    private fun notify(project: Project, message: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
            .createNotification(message, type).notify(project)
    }
}

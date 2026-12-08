package dev.jbport.robothub.autodetect

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.ui.BridgeDialogs
import dev.jbport.robothub.ui.QuickPickItem
import dev.jbport.robothub.webview.WebviewPage
import dev.jbport.robothub.webview.WebviewPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import javax.swing.Action
import javax.swing.JComponent

/** *Detect Hub and Create Program…*: `autodetect` → hub type / robot sizing → folder → `autodetect.createTemplate`. */
@Service(Service.Level.PROJECT)
class AutodetectService(private val project: Project, private val cs: CoroutineScope) {
    fun detectAndCreate() {
        cs.launch {
            try {
                val api = BridgeService.getInstance().api()
                // Cancelling only abandons the result; the bridge finishes its (≤ 10 s, motor-free) detection.
                val result = withBackgroundProgress(project, "Detecting hub devices…", cancellable = true) { api.autodetect() }
                var hubType: String? = null
                var answer: SizingAnswer? = null
                when (val step = AutodetectFlow.firstStep(result)) {
                    is AutodetectStep.PickHubType -> {
                        val index = BridgeDialogs.quickPick(
                            "New Pybricks Program", AutodetectFlow.HUB_TYPE_PLACEHOLDER, step.choices.map { QuickPickItem(it.label) },
                        ) ?: return@launch
                        hubType = step.choices[index].hubType
                    }
                    is AutodetectStep.ShowSizingPage -> {
                        hubType = step.hubType
                        answer = withContext(Dispatchers.EDT) { RobotSizingDialog(project, step.initialize).ask() }
                    }
                    is AutodetectStep.CreateTemplate -> hubType = step.hubType
                }
                val dir = withContext(Dispatchers.EDT) { chooseFolder() } ?: return@launch
                val created = api.autodetectCreateTemplate(AutodetectFlow.templateParams(hubType, result.devices, answer, dir))
                val path = created.path ?: return@launch
                val file = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByPath(path) }
                if (file == null) {
                    notify("Created $path, but could not open it.", NotificationType.WARNING)
                    return@launch
                }
                withContext(Dispatchers.EDT) { if (!project.isDisposed) OpenFileDescriptor(project, file).navigate(true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                notify(AutodetectFlow.errorMessage(e), NotificationType.ERROR)
            }
        }
    }

    private fun chooseFolder(): String? {
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
            .withTitle("Create Pybricks Program In")
            .withDescription("The new file is main.py (main_2.py, … if it exists)")
        return FileChooser.chooseFile(descriptor, project, project.guessProjectDir())?.toNioPath()?.toString()
    }

    private fun notify(message: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
            .createNotification(message, type).notify(project)
    }

    companion object {
        fun getInstance(project: Project): AutodetectService = project.service()
    }
}

/**
 * Modal dialog hosting the AutoDetectWebview (upstream `AutodetectPanel`). The page has its own OK/Cancel; the
 * dialog closes on its `submit`/`cancel` message. Closing the dialog otherwise counts as cancel (upstream defaults).
 */
class RobotSizingDialog(project: Project, private val initialize: JsonObject) : DialogWrapper(project, true) {
    private var answer: SizingAnswer = SizingAnswer.Cancel
    private var page: WebviewPanel? = null

    init {
        title = "Robot Sizing"
        init()
    }

    /** Shows the dialog (EDT) and returns the page's answer. */
    fun ask(): SizingAnswer {
        show()
        return answer
    }

    override fun createCenterPanel(): JComponent {
        val p = WebviewPanel(WebviewPage.AUTODETECT, disposable)
        page = p
        p.onPageReady { p.postMessage(initialize) }
        p.onMessage { msg ->
            val a = AutodetectFlow.parsePageMessage(msg) ?: return@onMessage
            answer = a
            close(if (a is SizingAnswer.Submit) OK_EXIT_CODE else CANCEL_EXIT_CODE)
        }
        return p.component.apply { preferredSize = JBUI.size(760, 640) }
    }

    override fun createActions(): Array<Action> = emptyArray()

    override fun createSouthPanel(): JComponent? = null

    override fun getPreferredFocusedComponent(): JComponent? = page?.component
}

/** Tools menu and LEGO Hub toolbar; enabled while a hub is connected. */
class DetectHubAndCreateProgramAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null &&
            HubSessionService.getInstance().state.value.connection == ConnectionPhase.CONNECTED
    }

    override fun actionPerformed(e: AnActionEvent) {
        AutodetectService.getInstance(e.project ?: return).detectAndCreate()
    }
}

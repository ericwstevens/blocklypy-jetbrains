package dev.jbport.robothub.run

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.DiagnosticInfo
import dev.jbport.robothub.toolwindow.HubToolWindowFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * Per-project state of LEGO Hub runs: the coroutine scope for [HubProgramProcessHandler]s, the active
 * run (one program at a time), the `diagnostic` balloon and autostart-on-save.
 */
@Service(Service.Level.PROJECT)
class LegoHubRunService(private val project: Project, val cs: CoroutineScope) {
    private val lock = Any()
    private var active: HubProgramProcessHandler? = null
    private var diagnostic: Notification? = null
    private var lastAutostart = 0L

    fun launchRun(handler: HubProgramProcessHandler, block: suspend () -> Unit): Job {
        synchronized(lock) { active = handler }
        clearDiagnostic()
        return cs.launch(Dispatchers.IO) { block() }
    }

    fun runEnded(handler: HubProgramProcessHandler) {
        synchronized(lock) { if (active === handler) active = null }
    }

    fun activeRun(): HubProgramProcessHandler? = synchronized(lock) { active }

    fun notifyNoHub(message: String) {
        NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
            .createNotification(message, "Connect a hub to run programs on it.", NotificationType.WARNING)
            .addAction(NotificationAction.createSimpleExpiring("Open LEGO Hub") { openHubToolWindow(project) })
            .notify(project)
    }

    /** Bridge `diagnostic`: a balloon with "Go to line"; replaced by the next one, cleared on the next run. */
    fun showDiagnostic(d: DiagnosticInfo, runFile: Path) {
        cs.launch(Dispatchers.IO) {
            val roots = readAction { ProjectRootManager.getInstance(project).contentRoots.mapNotNull { runCatching { it.toNioPath() }.getOrNull() } }
            val path = TracebackLinks.resolve(d.file, runFile, roots) { Files.isRegularFile(it) }
            val vf = path?.let { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }
            val line = d.line ?: 1
            val where = (vf?.name ?: d.file.substringAfterLast('/')) + ":$line"
            val n = NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
                .createNotification("Python error on the hub", "${escape(d.message)}<br>$where", NotificationType.ERROR)
            if (vf != null) n.addAction(NotificationAction.createSimple("Go to line") { navigate(vf, line) })
            synchronized(lock) {
                diagnostic?.expire()
                diagnostic = n
            }
            n.notify(project)
        }
    }

    fun clearDiagnostic() {
        synchronized(lock) {
            diagnostic?.expire()
            diagnostic = null
        }
    }

    private fun navigate(vf: VirtualFile, line: Int) {
        OpenFileDescriptor(project, vf, (line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    /**
     * Autostart on save: runs [file] like "Run Current File on Hub", at most once per
     * [AUTOSTART_DEBOUNCE_MS]; skipped while a run is still compiling/uploading (upstream behaviour).
     */
    fun autostart(file: VirtualFile) {
        val previous = synchronized(lock) {
            val now = System.currentTimeMillis()
            if (now - lastAutostart < AUTOSTART_DEBOUNCE_MS) return
            val running = active
            if (running != null && running.phase != HubProgramProcessHandler.Phase.RUNNING &&
                running.phase != HubProgramProcessHandler.Phase.DONE
            ) return
            lastAutostart = now
            running
        }
        cs.launch {
            // Let the save finish first; stop the previous run so the IDE does not ask "Stop and rerun?".
            delay(100)
            if (previous != null && !previous.isProcessTerminated) {
                previous.destroyProcess()
                var waited = 0L
                while (!previous.isProcessTerminated && waited < STOP_WAIT_MS) {
                    delay(100)
                    waited += 100
                }
            }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed && file.isValid) runFile(project, file)
            }
        }
    }

    companion object {
        private const val AUTOSTART_DEBOUNCE_MS = 1_000L
        private const val STOP_WAIT_MS = 7_000L

        fun getInstance(project: Project): LegoHubRunService = project.service()

        fun openHubToolWindow(project: Project) {
            ToolWindowManager.getInstance(project).getToolWindow(HubToolWindowFactory.ID)?.activate(null)
        }

        /** Reuses the LEGO Hub run configuration for [file] or creates a temporary one, and runs it. Call on the EDT. */
        fun runFile(project: Project, file: VirtualFile) {
            val settings = findOrCreateSettings(project, file)
            RunManager.getInstance(project).selectedConfiguration = settings
            ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
        }

        private fun findOrCreateSettings(project: Project, file: VirtualFile): RunnerAndConfigurationSettings {
            val runManager = RunManager.getInstance(project)
            val type = LegoHubRunConfigurationType.getInstance()
            val path = file.toNioPath()
            runManager.getConfigurationSettingsList(type)
                .firstOrNull { (it.configuration as? LegoHubRunConfiguration)?.resolvedFile() == path }
                ?.let { return it }
            val settings = runManager.createConfiguration(file.nameWithoutExtension, type.factory)
            (settings.configuration as LegoHubRunConfiguration).apply {
                setFile(file)
                setGeneratedName()
            }
            settings.isTemporary = true
            runManager.setTemporaryConfiguration(settings)
            return settings
        }

        private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

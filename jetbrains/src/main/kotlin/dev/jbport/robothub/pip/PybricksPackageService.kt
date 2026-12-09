package dev.jbport.robothub.pip

import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.EditorNotifications
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.jetbrains.python.sdk.PythonSdkUtil
import dev.jbport.robothub.bridge.BridgeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The interpreter the pip helper works on. [python] is null for remote/unsupported SDKs. */
data class PythonTarget(val sdk: Sdk, val python: String?) {
    val name: String get() = sdk.name
}

/**
 * App-level cache of [PybricksStatus] per interpreter path (one `python -c` per interpreter and [TTL_MS]).
 * Checks run on [Dispatchers.IO]; concurrent requests for one interpreter share the same run.
 */
@Service(Service.Level.APP)
class PybricksStatusCache(private val cs: CoroutineScope) {
    private data class Entry(val status: PybricksStatus, val at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val inFlight = ConcurrentHashMap<String, Deferred<PybricksStatus>>()

    /** Cached status (possibly stale), or null if never checked. Never blocks. */
    fun peek(python: String): PybricksStatus? = entries[python]?.status

    fun isFresh(python: String): Boolean = entries[python]?.let { System.currentTimeMillis() - it.at < TTL_MS } == true

    /** Runs the check (or joins the running one) and caches the result. */
    suspend fun refresh(python: String): PybricksStatus {
        val job = inFlight.computeIfAbsent(python) { key ->
            cs.async(Dispatchers.IO) {
                try {
                    PybricksPip.detect(key).also { entries[key] = Entry(it, System.currentTimeMillis()) }
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return job.await()
    }

    /** Refreshes in the background when stale; [onChanged] runs if the status differs from the cached one. */
    fun refreshIfStale(python: String, onChanged: () -> Unit) {
        if (isFresh(python) || inFlight.containsKey(python)) return
        val before = peek(python)
        cs.launch { if (refresh(python) != before) onChanged() }
    }

    fun invalidateAll() {
        entries.replaceAll { _, e -> e.copy(at = 0) }
    }

    companion object {
        const val TTL_MS = 2 * 60_000L
        fun getInstance(): PybricksStatusCache = service()
    }
}

/**
 * Pip helper of one project (upstream `pip-check.ts`): finds the project's Python SDK, checks for the `pybricks`
 * package and installs/upgrades it with `<python> -m pip install --upgrade pybricks` under background progress.
 *
 * PyCharm 2026.3's `PythonPackageManager` install/list API is `@ApiStatus.Internal`/`@Experimental` or deprecated
 * (`forSdk`), so the helper runs pip itself, like upstream does.
 */
@Service(Service.Level.PROJECT)
class PybricksPackageService(private val project: Project, private val cs: CoroutineScope) {
    /** *Install or Upgrade Pybricks Package*: confirm (Install vs Upgrade), run pip, report. */
    fun installOrUpgrade(fileHint: VirtualFile? = null) {
        cs.launch {
            val target = findTarget(fileHint) ?: return@launch
            val python = target.python ?: return@launch
            val before = withBackgroundProgress(project, "Checking the pybricks package…", cancellable = true) {
                PybricksStatusCache.getInstance().refresh(python)
            }
            confirmAndInstall(target, python, before)
        }
    }

    /** Upstream `ensurePybricksOnce`: once per IDE, offer the install if the package is missing. Non-blocking. */
    fun ensurePybricksOnce() {
        val props = PropertiesComponent.getInstance()
        if (props.getBoolean(PROMPT_SHOWN_KEY, false)) return
        cs.launch {
            val target = findTarget(null, quiet = true) ?: return@launch
            val python = target.python ?: return@launch
            val status = PybricksStatusCache.getInstance().refresh(python)
            when (PybricksPip.ensureDecision(props.getBoolean(PROMPT_SHOWN_KEY, false), status)) {
                EnsureDecision.SKIP -> Unit
                EnsureDecision.MARK_SILENTLY -> props.setValue(PROMPT_SHOWN_KEY, true)
                EnsureDecision.ASK -> {
                    props.setValue(PROMPT_SHOWN_KEY, true)
                    confirmAndInstall(target, python, status)
                }
            }
        }
    }

    /** Banner *Install*: no confirmation (the banner already asked), straight to pip. */
    fun installFromBanner(fileHint: VirtualFile?) {
        cs.launch {
            val target = findTarget(fileHint) ?: return@launch
            val python = target.python ?: return@launch
            runInstall(target, python, PybricksStatusCache.getInstance().peek(python))
        }
    }

    private suspend fun confirmAndInstall(target: PythonTarget, python: String, before: PybricksStatus) {
        if (before is PybricksStatus.Unknown) {
            notify("Could not check $python for the pybricks package: ${before.reason}", NotificationType.WARNING)
            return
        }
        val prompt = PybricksPip.prompt((before as? PybricksStatus.Installed)?.version)
        val ok = withContext(Dispatchers.EDT) {
            MessageDialogBuilder.okCancel(prompt.title, "${prompt.message}\n\nInterpreter: $python")
                .yesText(prompt.button)
                .noText("Cancel")
                .ask(project)
        }
        if (ok) runInstall(target, python, before)
    }

    private suspend fun runInstall(target: PythonTarget, python: String, before: PybricksStatus?) {
        val cache = PybricksStatusCache.getInstance()
        try {
            val out = withBackgroundProgress(project, "Installing pybricks into ${target.name}…", cancellable = true) {
                PybricksPip.run(PybricksPip.installCommand(python), INSTALL_TIMEOUT_MS)
            }
            val after = cache.refresh(python)
            refreshSitePackages(target.sdk)
            withContext(Dispatchers.EDT) { EditorNotifications.getInstance(project).updateAllNotifications() }
            val message = PybricksPip.resultMessage(before, after, target.name)
            if (out.exitCode == 0 && !out.isTimeout && message != null) {
                notify(message, NotificationType.INFORMATION)
            } else {
                val reason = if (out.isTimeout) "pip timed out" else PybricksPip.errorSummary(out.stderr.ifBlank { out.stdout }) ?: "exit code ${out.exitCode}"
                notifyFailure("Could not install pybricks: $reason", "${PybricksPip.installCommand(python).joinToString(" ")}\n\n${out.stdout}\n${out.stderr}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("pybricks install failed", e)
            notifyFailure("Could not install pybricks: ${e.message}", e.stackTraceToString())
        }
    }

    /** Lets the IDE pick up the new package for completion (indexing follows the VFS refresh). */
    private suspend fun refreshSitePackages(sdk: Sdk) {
        val dir = readAction { PythonSdkUtil.getSitePackagesDirectory(sdk) } ?: return
        VfsUtil.markDirtyAndRefresh(true, true, true, dir)
    }

    /**
     * The project's Python SDK (module of [fileHint] first). Without one, shows a balloon with
     * *Configure Python Interpreter* unless [quiet].
     */
    suspend fun findTarget(fileHint: VirtualFile?, quiet: Boolean = false): PythonTarget? {
        val sdk = readAction { findSdk(project, fileHint) }
        if (sdk == null) {
            if (!quiet) notifyNoSdk()
            return null
        }
        val python = executable(sdk)
        if (python == null && !quiet) {
            notify("The interpreter ${sdk.name} is not a local Python interpreter; install pybricks with its own tools.", NotificationType.WARNING)
        }
        return PythonTarget(sdk, python)
    }

    private fun notifyNoSdk() {
        val n = group().createNotification("No Python interpreter is configured for this project.", NotificationType.WARNING)
        n.addAction(NotificationAction.createSimpleExpiring("Configure Python Interpreter") { openInterpreterSettings(project) })
        n.notify(project)
    }

    private fun notifyFailure(message: String, details: String) {
        val n = group().createNotification(message, NotificationType.ERROR)
        n.addAction(NotificationAction.createSimple("Show Details") { showDetails(details) })
        n.notify(project)
    }

    private fun showDetails(text: String) {
        val area = JBTextArea(text).apply {
            isEditable = false
            font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
        }
        DialogBuilder(project).apply {
            setTitle("Pybricks Install Output")
            setCenterPanel(JBScrollPane(area).apply { preferredSize = JBUI.size(720, 420) })
            addOkAction()
        }.show()
    }

    private fun notify(message: String, type: NotificationType) {
        group().createNotification(message, type).notify(project)
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)

    companion object {
        /** Same idea as upstream's globalState key. */
        const val PROMPT_SHOWN_KEY = "dev.jbport.robothub.pybricksInstallPromptShown"
        private const val INSTALL_TIMEOUT_MS = 10 * 60_000
        private const val INTERPRETER_CONFIGURABLE_ID = "com.jetbrains.python.configuration.PyActiveSdkModuleConfigurable"

        fun getInstance(project: Project): PybricksPackageService = project.service()

        /** Call inside a read action. */
        fun findSdk(project: Project, fileHint: VirtualFile?): Sdk? {
            if (project.isDisposed) return null
            fileHint?.let { ModuleUtilCore.findModuleForFile(it, project) }?.let { PythonSdkUtil.findPythonSdk(it) }?.let { return it }
            ModuleManager.getInstance(project).modules.firstNotNullOfOrNull { PythonSdkUtil.findPythonSdk(it) }?.let { return it }
            return ProjectRootManager.getInstance(project).projectSdk?.takeIf { PythonSdkUtil.isPythonSdk(it) }
        }

        /** Local interpreter executable, or null for remote / missing ones. */
        fun executable(sdk: Sdk): String? {
            if (PythonSdkUtil.isRemote(sdk)) return null
            val home = sdk.homePath ?: return null
            return home.takeIf { File(it).isFile }
        }

        fun openInterpreterSettings(project: Project) {
            ShowSettingsUtil.getInstance().showSettingsDialog(
                project,
                { it is SearchableConfigurable && it.id == INTERPRETER_CONFIGURABLE_ID },
                null,
            )
        }
    }
}

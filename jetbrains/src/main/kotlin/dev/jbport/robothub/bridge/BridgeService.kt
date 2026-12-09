package dev.jbport.robothub.bridge

import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.EnvironmentUtil
import dev.jbport.robothub.settings.HubSettings
import dev.jbport.robothub.settings.HubSettingsConfigurable
import dev.jbport.robothub.settings.HubSettingsState
import dev.jbport.robothub.settings.WireSettings
import dev.jbport.robothub.ui.BridgeDialogs
import dev.jbport.robothub.ui.QuickPickItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed class BridgeState {
    data object Stopped : BridgeState()
    data object Starting : BridgeState()
    data class Running(val api: BridgeApi, val info: InitializeResult) : BridgeState()
    data class Restarting(val reason: String, val delayMs: Long) : BridgeState()
    /** Gave up (bridge/node not found, or too many crashes). [start] tries again. */
    data class Failed(val reason: String) : BridgeState()
}

/**
 * Supervises the single Node bridge process for this IDE (one hub connection per machine):
 * spawn, `initialize`, crash restart with backoff, clean shutdown on dispose.
 * UI code observes [state] and [events]; nothing here touches Swing.
 */
@Service(Service.Level.APP)
class BridgeService(private val cs: CoroutineScope) : Disposable {
    private val _state = MutableStateFlow<BridgeState>(BridgeState.Stopped)
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 4096)
    /** Bridge notifications in arrival order (`refresh` debounced). Hub connections do not survive a restart. */
    val events: SharedFlow<BridgeEvent> = _events.asSharedFlow()

    @Volatile private var current: BridgeProcess? = null
    @Volatile private var disposed = false
    /** Set while [restart] shuts the current process down on purpose (no crash handling). */
    @Volatile private var stopping = false
    private var supervisor: Job? = null
    /** `node --version` results, once per executable. */
    private val nodeProbe = NodeVersionProbe()
    /** The Node problem the last balloon was about ([failNode]). */
    @Volatile private var nodeProblemNotified: String? = null
    private val restartMutex = Mutex()

    private val refreshLock = Any()
    private var pendingRefresh: BridgeEvent.Refresh? = null
    private var refreshJob: Job? = null

    /** Starts the bridge if it is not running or has failed. Non-blocking. */
    fun start() {
        synchronized(this) {
            if (disposed || supervisor?.isActive == true) return
            supervisor = cs.launch(Dispatchers.IO) { supervise() }
        }
    }

    /** Starts the bridge if needed and waits until it is initialized; throws [RpcException] if it failed. */
    suspend fun api(): BridgeApi {
        start()
        return when (val s = state.first { it is BridgeState.Running || it is BridgeState.Failed }) {
            is BridgeState.Running -> s.api
            else -> throw RpcException(RpcErrorCodes.CANCELLED, (s as BridgeState.Failed).reason)
        }
    }

    /**
     * Shuts the bridge down cleanly (hub disconnects) and starts a new one; also recovers from [BridgeState.Failed].
     * Non-blocking.
     */
    fun restart() {
        cs.launch(Dispatchers.IO) {
            restartMutex.withLock {
                val job: Job?
                synchronized(this@BridgeService) {
                    if (disposed) return@withLock
                    stopping = true
                    job = supervisor
                }
                try {
                    current?.let { proc -> runCatching { withTimeout(12_000) { proc.shutdown() } } }
                    job?.cancelAndJoin()
                    current = null
                } finally {
                    synchronized(this@BridgeService) {
                        stopping = false
                        supervisor = null
                    }
                }
                _state.value = BridgeState.Stopped
                start()
            }
        }
    }

    /** Settings page applied: restart for path changes, else push the changed wire keys if running. */
    fun onSettingsChanged(old: HubSettingsState, new: HubSettingsState) {
        if (WireSettings.needsRestart(old, new)) {
            if (state.value !is BridgeState.Stopped) restart()
            return
        }
        val changed = WireSettings.diff(old, new).toMutableMap()
        val running = state.value as? BridgeState.Running ?: return
        // A new plot filter goes through deviceNotifications.setFilter, which also re-arms notifications and resets the plot.
        val newFilter = if (WireSettings.DEVICE_NOTIFICATION_PLOT_FILTER in changed && SET_FILTER_METHOD in running.info.methods) {
            changed.remove(WireSettings.DEVICE_NOTIFICATION_PLOT_FILTER)
            new.deviceNotificationPlotFilter.trim()
        } else {
            null
        }
        if (changed.isEmpty() && newFilter == null) return
        cs.launch(Dispatchers.IO) {
            try {
                if (changed.isNotEmpty()) running.api.updateSettings(changed)
                newFilter?.let { running.api.deviceNotificationsSetFilter(it) }
            } catch (e: RpcException) {
                thisLogger().warn("Robot Hub: settings.update failed: $e")
            }
        }
    }

    /** Runs [listener] for every event in [cs] until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: suspend (BridgeEvent) -> Unit) {
        val job = cs.launch { events.collect { listener(it) } }
        com.intellij.openapi.util.Disposer.register(parent) { job.cancel() }
    }

    private suspend fun supervise() {
        val crashes = ArrayDeque<Long>()
        var backoff = INITIAL_BACKOFF_MS
        while (cs.isActive && !disposed && !stopping) {
            val settings = HubSettings.getInstance().snapshot()
            val nodeResolution = BridgeLocator.resolveNode(
                settings.nodePath,
                BridgeLocator.nodeCandidates(shellPath(), System::getenv),
                nodeProbe::version,
            )
            if (nodeResolution !is NodeResolution.Found) {
                failNode(nodeResolution)
                return
            }
            nodeProblemNotified = null
            val node = nodeResolution.node
            val script = BridgeLocator.findBridgeScript(settings.bridgePath)
            if (script == null) {
                fail(
                    if (settings.bridgePath.isNotBlank()) {
                        "bridge.js not found at ${settings.bridgePath} (Settings ▸ Tools ▸ LEGO Hub)"
                    } else {
                        "the plugin's bundled bridge is missing (reinstall the plugin, or set -D${BridgeLocator.BRIDGE_PROPERTY} or ${BridgeLocator.BRIDGE_ENV})"
                    },
                )
                return
            }
            val startedAt = System.currentTimeMillis()
            val reason = try {
                runOnce(node, script)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("Robot Hub bridge failed", e)
                "start failed: ${e.message}"
            }
            if (disposed || stopping || !cs.isActive) return
            val now = System.currentTimeMillis()
            if (now - startedAt > STABLE_MS) backoff = INITIAL_BACKOFF_MS
            crashes.addLast(now)
            while (crashes.isNotEmpty() && now - crashes.first() > 60_000) crashes.removeFirst()
            if (crashes.size > MAX_RESTARTS_PER_MINUTE) {
                fail("bridge keeps crashing ($reason)")
                return
            }
            _state.value = BridgeState.Restarting(reason, backoff)
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /** Runs one bridge process until it exits; returns a description of why it ended. */
    private suspend fun runOnce(node: java.io.File, script: java.io.File): String {
        _state.value = BridgeState.Starting
        val env = buildMap {
            // Lets Node find its own tools when the IDE was started from the Dock (minimal PATH).
            shellPath()?.let { put("PATH", it) }
        }
        val proc = BridgeProcess.start(
            node, script, emptyList(), cs, env,
            onRequest = ::handleBridgeRequest,
            onNotification = ::handleNotification,
            onStderr = { thisLogger().info("bridge: $it") },
        )
        current = proc
        try {
            if (disposed) return "disposed"
            val app = ApplicationInfo.getInstance()
            val info = proc.api.initialize(
                workspaceRoots = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath },
                settings = WireSettings.toWire(HubSettings.getInstance().snapshot()),
                clientName = app.versionName,
                clientVersion = app.fullVersion,
            )
            thisLogger().info("Robot Hub bridge ${info.bridgeVersion} ready (protocol ${info.protocolVersion}, layers ${info.layers})")
            _state.value = BridgeState.Running(proc.api, info)
            val code = proc.awaitExit()
            if (disposed || stopping) return "stopped"
            val reason = "bridge exited with code $code"
            thisLogger().warn("$reason; stderr tail:\n${proc.stderrTail().joinToString("\n")}")
            return reason
        } catch (e: RpcException) {
            thisLogger().warn("Robot Hub bridge initialize failed: $e; stderr tail:\n${proc.stderrTail().joinToString("\n")}")
            proc.destroy()
            return "initialize failed: ${e.message}"
        } finally {
            // On dispose/scope cancellation, leave the process to dispose() for a clean shutdown.
            if (!disposed && !stopping && cs.isActive) {
                if (current === proc) current = null
                if (proc.process.isAlive) proc.destroy()
            }
        }
    }

    /**
     * No usable Node.js: [BridgeState.Failed] every time, but the balloon only once per distinct problem (same path
     * and version), so restarts and repeated Connect clicks do not stack balloons. A working Node resets it.
     */
    private fun failNode(resolution: NodeResolution) {
        val detail = resolution.describe()
        thisLogger().warn("Robot Hub bridge: Node.js ${NodeVersion.MIN_MAJOR}+ needed. $detail")
        _state.value = BridgeState.Failed("Node.js ${NodeVersion.MIN_MAJOR} or newer is needed. $detail")
        val key = resolution.toString()
        if (nodeProblemNotified == key) return
        nodeProblemNotified = key
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(NODE_NEEDED_TITLE, detail, NotificationType.WARNING)
            .addAction(
                NotificationAction.createSimple("Open Settings") {
                    ShowSettingsUtil.getInstance().showSettingsDialog(null, HubSettingsConfigurable::class.java)
                },
            )
            .addAction(NotificationAction.createSimple("Download Node.js") { BrowserUtil.browse(NODE_DOWNLOAD_URL) })
            .notify(null)
    }

    private fun fail(reason: String) {
        thisLogger().warn("Robot Hub bridge: $reason")
        _state.value = BridgeState.Failed(reason)
        notify("Robot Hub bridge stopped: $reason", NotificationType.ERROR)
    }

    private fun handleNotification(method: String, params: JsonElement?) {
        val event = BridgeEvent.parse(method, params)
        if (event is BridgeEvent.Log) {
            // Phase 3/4 adds a console; until then the upstream debug channel goes to idea.log.
            if (!event.isClear) thisLogger().debug("bridge log: ${event.message}")
            return
        }
        if (event is BridgeEvent.Refresh) {
            debounceRefresh(event)
        } else if (!_events.tryEmit(event)) {
            thisLogger().warn("Robot Hub: event buffer full, dropped $method")
        }
    }

    /** Coalesces bursts of `refresh` hints into one event per [REFRESH_DEBOUNCE_MS]. */
    private fun debounceRefresh(event: BridgeEvent.Refresh) {
        synchronized(refreshLock) {
            val prev = pendingRefresh
            pendingRefresh = if (prev == null) event
            else BridgeEvent.Refresh(event.deviceId, prev.staleCheck || event.staleCheck, prev.statusOnly && event.statusOnly)
            refreshJob?.cancel()
            refreshJob = cs.launch {
                delay(REFRESH_DEBOUNCE_MS)
                val merged = synchronized(refreshLock) { pendingRefresh.also { pendingRefresh = null } }
                merged?.let { _events.emit(it) }
            }
        }
    }

    /** Bridge → IDE requests (§7). Dialogs run on the EDT; this coroutine just suspends until answered. */
    private suspend fun handleBridgeRequest(method: String, params: JsonElement?): JsonElement {
        val p = params.asObject()
        return when (method) {
            "ui.message" -> {
                val level = p.str("level") ?: "info"
                val message = p.str("message") ?: ""
                val items = p.strings("items")
                val choice = if (items.isEmpty()) {
                    notify(message, notificationType(level))
                    null
                } else {
                    BridgeDialogs.message(level, message, items, p.bool("modal") ?: false)
                }
                buildJsonObject { put("choice", choice) }
            }
            "ui.quickPick" -> {
                val items = (p["items"] as? JsonArray)?.map { item ->
                    val o = item.asObject()
                    QuickPickItem(o.str("label") ?: "", o.str("description"), o.str("detail"))
                } ?: emptyList()
                val index = BridgeDialogs.quickPick(p.str("title"), p.str("placeHolder"), items)
                buildJsonObject { put("index", index) }
            }
            "ui.inputBox" -> {
                val value = BridgeDialogs.inputBox(
                    p.str("title"), p.str("prompt"), p.str("value"), p.str("placeHolder"), p.bool("password") ?: false,
                )
                buildJsonObject { put("value", value) }
            }
            "fs.read" -> buildJsonObject { put("text", JsonNull) }
            "editor.saveAll" -> {
                withContext(Dispatchers.IO) {
                    ApplicationManager.getApplication().invokeAndWait(
                        { FileDocumentManager.getInstance().saveAllDocuments() },
                        ModalityState.defaultModalityState(),
                    )
                }
                JsonObject(emptyMap())
            }
            else -> throw RpcException(RpcErrorCodes.METHOD_NOT_FOUND, "$method is not supported by the IDE")
        }
    }

    private fun notificationType(level: String) = when (level) {
        "error" -> NotificationType.ERROR
        "warn" -> NotificationType.WARNING
        else -> NotificationType.INFORMATION
    }

    private fun notify(message: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(message, type)
            .notify(null)
    }

    private fun shellPath(): String? =
        runCatching { EnvironmentUtil.getValue("PATH") }.getOrNull() ?: System.getenv("PATH")

    override fun dispose() {
        disposed = true
        val proc = current ?: return
        // Never block the EDT: shut down on a plain thread. If the JVM exits first, stdin closes and
        // the bridge still disconnects the hub and exits 0 (protocol §2.4).
        Thread({ runBlocking { withTimeout(12_000) { proc.shutdown() } } }, "robot-hub-bridge-shutdown")
            .apply { isDaemon = true }.start()
    }

    companion object {
        const val NOTIFICATION_GROUP = "Robot Hub"
        const val NODE_NEEDED_TITLE = "Node.js ${NodeVersion.MIN_MAJOR} or newer is needed for the LEGO hub connection"
        const val NODE_DOWNLOAD_URL = "https://nodejs.org/en/download"
        private const val SET_FILTER_METHOD = "deviceNotifications.setFilter"
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val STABLE_MS = 60_000L
        private const val MAX_RESTARTS_PER_MINUTE = 3
        private const val REFRESH_DEBOUNCE_MS = 250L

        fun getInstance(): BridgeService = service()
    }
}

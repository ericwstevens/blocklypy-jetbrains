package dev.jbport.robothub.hub

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.Disposer
import dev.jbport.robothub.bridge.BridgeApi
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.BridgeState
import dev.jbport.robothub.bridge.DeviceInfo
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.bridge.SlotInfo
import dev.jbport.robothub.repl.OutputRouter
import dev.jbport.robothub.settings.HubSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hub session state for the UI (tool window, status bar): device list, scanning, connection,
 * auto-connect. Talks to [BridgeService]; never touches Swing except through [observe].
 */
@Service(Service.Level.APP)
class HubSessionService(private val cs: CoroutineScope) {
    private val bridge = BridgeService.getInstance()
    private val lock = Any()
    private val model = DeviceListModel()
    private val autoConnect = AutoConnectPolicy()
    private var bridgeStatus = BridgeStatus.STOPPED
    private var bridgeReason: String? = null
    private var scanning = false
    private var hubInfo: List<Pair<String, String>> = emptyList()
    private var statusMessage: String? = null
    private var statusClearJob: Job? = null
    private var slots: List<SlotInfo>? = null
    private var slotsError: String? = null
    private val router = OutputRouter()

    private val _state = MutableStateFlow(HubUiState())
    val state: StateFlow<HubUiState> = _state.asStateFlow()

    init {
        // Undispatched: subscribe before anything can start the bridge, so no event is missed.
        cs.launch(start = CoroutineStart.UNDISPATCHED) { bridge.events.collect { onEvent(it) } }
        cs.launch(start = CoroutineStart.UNDISPATCHED) { bridge.state.collect { onBridgeState(it) } }
    }

    /** Starts the bridge if needed (non-blocking). */
    fun ensureStarted() = bridge.start()

    /** Calls [onEdt] on the EDT with every state until [parent] is disposed. */
    fun observe(parent: Disposable, onEdt: (HubUiState) -> Unit) {
        val job = cs.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { state.collect { onEdt(it) } }
        Disposer.register(parent) { job.cancel() }
    }

    fun startScan() = launchAction("Scan failed") { api ->
        val r = api.scan("start")
        synchronized(lock) {
            scanning = r.scanning
            model.snapshot(r.devices)
        }
        publish()
        r.devices.forEach { maybeAutoConnect(it.deviceId) }
    }

    private fun refreshDevices() = launchAction("Could not refresh the hub list") { api ->
        val r = api.scan(null)
        synchronized(lock) {
            scanning = r.scanning
            model.snapshot(r.devices)
        }
        publish()
    }

    fun stopScan() = launchAction("Could not stop scanning") { api ->
        val r = api.scan("stop")
        synchronized(lock) { scanning = r.scanning }
        publish()
    }

    fun connect(deviceId: String) {
        autoConnect.onManualConnect()
        doConnect(deviceId)
    }

    fun disconnect() {
        autoConnect.onManualDisconnect()
        launchAction("Disconnect failed") { it.disconnect() }
    }

    fun stopProgram() = launchAction("Stop failed") { it.stop() }

    fun restartBridge() = bridge.restart()

    /**
     * For a program run: returns the connected hub, waiting for a connection in progress, or connects
     * to the last hub when [autoConnect] is set. Throws [NoHubException] / [RpcException] otherwise.
     */
    suspend fun ensureConnected(autoConnect: Boolean, progress: (String) -> Unit): DeviceInfo {
        val api = bridge.api()
        val timeoutMs = HubSettings.getInstance().snapshot().connectionTimeoutSec.coerceAtLeast(1) * 1000L
        connectedDevice()?.let { return it }
        if (state.value.connection == ConnectionPhase.CONNECTING) {
            progress("Waiting for the hub connection…")
            withTimeoutOrNull(timeoutMs + 5_000) { state.first { it.connection != ConnectionPhase.CONNECTING } }
            connectedDevice()?.let { return it }
        }
        val last = HubSettings.getInstance().snapshot().lastDeviceId
        if (!autoConnect || last.isBlank()) throw NoHubException("No hub connected.")
        progress("Connecting to ${last.substringAfter(':')}…")
        this.autoConnect.onManualConnect()
        try {
            val r = api.connect(last, timeoutMs)
            synchronized(lock) {
                hubInfo = r.info
                r.device?.let { model.found(it) }
            }
            publish()
        } catch (e: RpcException) {
            // Busy: an auto-connect started at the same moment; wait for it below.
            if (e.code != RpcErrorCodes.BUSY) throw e
        }
        withTimeoutOrNull(timeoutMs + 5_000) { state.first { it.connection != ConnectionPhase.CONNECTING } }
        return connectedDevice() ?: throw NoHubException("Could not connect to ${last.substringAfter(':')}.")
    }

    private fun connectedDevice(): DeviceInfo? =
        state.value.takeIf { it.connection == ConnectionPhase.CONNECTED }?.activeDevice

    fun refreshSlots() = launchAction("Could not list slots") { api -> loadSlots(api) }

    fun moveSlot(from: Int, to: Int) = launchAction("Could not move slot $from to $to") { api ->
        try {
            api.slotsMove(from, to)
        } finally {
            loadSlots(api)
        }
    }

    /** Clears one slot, or all of them when [slot] is null. */
    fun clearSlot(slot: Int?) = launchAction(if (slot == null) "Could not clear the slots" else "Could not clear slot $slot") { api ->
        try {
            api.slotsClear(slot)
        } finally {
            loadSlots(api)
        }
    }

    private suspend fun loadSlots(api: BridgeApi) {
        if (!state.value.isHubOs) {
            synchronized(lock) { slots = null; slotsError = null }
            publish()
            return
        }
        try {
            val list = api.slotsList()
            synchronized(lock) { slots = list.sortedBy { it.slot }; slotsError = null }
        } catch (e: RpcException) {
            synchronized(lock) {
                when (e.code) {
                    RpcErrorCodes.NOT_SUPPORTED, RpcErrorCodes.NOT_CONNECTED -> { slots = null; slotsError = null }
                    else -> { slots = slots ?: emptyList(); slotsError = e.message }
                }
            }
        }
        publish()
    }

    private fun refreshSlotsQuietly() {
        cs.launch(Dispatchers.IO) {
            try {
                loadSlots(bridge.api())
            } catch (e: RpcException) {
                thisLogger().info("Robot Hub: slots.list failed: $e")
            }
        }
    }

    private fun doConnect(deviceId: String) = launchAction("Could not connect to the hub") { api ->
        val timeoutMs = HubSettings.getInstance().snapshot().connectionTimeoutSec.coerceAtLeast(1) * 1000L
        val r = api.connect(deviceId, timeoutMs)
        synchronized(lock) {
            hubInfo = r.info
            r.device?.let { model.found(it) }
        }
        publish()
    }

    private fun maybeAutoConnect(deviceId: String) {
        val settings = HubSettings.getInstance().snapshot()
        val phase = synchronized(lock) { model.phase }
        if (autoConnect.tryClaim(settings.autoConnectLastDevice, settings.lastDeviceId, deviceId, phase)) {
            thisLogger().info("Robot Hub: auto-connecting to $deviceId")
            doConnect(deviceId)
        }
    }

    private fun onBridgeState(s: BridgeState) {
        synchronized(lock) {
            bridgeStatus = when (s) {
                is BridgeState.Stopped -> BridgeStatus.STOPPED
                is BridgeState.Starting -> BridgeStatus.STARTING
                is BridgeState.Running -> BridgeStatus.RUNNING
                is BridgeState.Restarting -> BridgeStatus.RESTARTING
                is BridgeState.Failed -> BridgeStatus.FAILED
            }
            bridgeReason = (s as? BridgeState.Restarting)?.reason ?: (s as? BridgeState.Failed)?.reason
            if (s !is BridgeState.Running) {
                // Hub connections do not survive a bridge restart.
                model.clear()
                scanning = false
                hubInfo = emptyList()
                slots = null
                slotsError = null
                router.route(BridgeEvent.ConnectionState(null, "disconnected", null))
            }
        }
        publish()
        // The bridge starts scanning after initialize; fetch the current list.
        if (s is BridgeState.Running) startScan()
    }

    private fun onEvent(e: BridgeEvent) {
        val replChanged = synchronized(lock) {
            val was = router.replActive
            router.route(e)
            was != router.replActive
        }
        if (replChanged) publish()
        when (e) {
            is BridgeEvent.DeviceFound -> {
                synchronized(lock) { model.found(e.device) }
                publish()
                maybeAutoConnect(e.device.deviceId)
            }
            is BridgeEvent.DeviceLost -> {
                synchronized(lock) { model.lost(e.deviceId) }
                publish()
            }
            is BridgeEvent.ScanState -> {
                synchronized(lock) { scanning = e.scanning }
                publish()
            }
            is BridgeEvent.ConnectionState -> {
                synchronized(lock) {
                    model.connection(e.state, e.device, e.deviceId)
                    if (e.state != "connected") hubInfo = emptyList()
                }
                if (e.state == "connected") (e.device?.deviceId ?: e.deviceId)?.let { HubSettings.getInstance().rememberDevice(it) }
                if (e.state != "connected") synchronized(lock) { slots = null; slotsError = null }
                publish()
                if (e.state == "connected" && state.value.isHubOs) refreshSlotsQuietly()
            }
            // An upload changes the slot contents.
            is BridgeEvent.ProgramState -> if (e.state == "running" && !e.isRepl && state.value.isHubOs) refreshSlotsQuietly()
            is BridgeEvent.Status -> (e.message ?: e.text)?.takeIf { it.isNotBlank() }?.let { showStatusMessage(it) }
            // `scan` without an action returns a snapshot only (does not start scanning).
            is BridgeEvent.Refresh -> if (!e.statusOnly) refreshDevices()
            else -> {}
        }
    }

    private fun showStatusMessage(text: String) {
        synchronized(lock) {
            statusMessage = text
            statusClearJob?.cancel()
            statusClearJob = cs.launch {
                delay(STATUS_MESSAGE_MS)
                synchronized(lock) { if (statusMessage == text) statusMessage = null }
                publish()
            }
        }
        publish()
    }

    private fun publish() {
        _state.value = synchronized(lock) {
            HubUiState(
                bridge = bridgeStatus,
                bridgeReason = bridgeReason,
                scanning = scanning,
                devices = model.entries(),
                connection = model.phase,
                activeDevice = model.activeDevice,
                hubInfo = hubInfo,
                statusMessage = statusMessage,
                slots = slots,
                slotsError = slotsError,
                replOpen = router.replActive,
            )
        }
    }

    private fun launchAction(failure: String, block: suspend (BridgeApi) -> Unit): Job = cs.launch(Dispatchers.IO) {
        try {
            block(bridge.api())
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            thisLogger().info("Robot Hub: $failure: $e")
            if (bridge.state.value is BridgeState.Failed) return@launch // BridgeService already notified
            NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
                .createNotification("$failure: ${e.message}", NotificationType.WARNING)
                .notify(null)
        }
    }

    companion object {
        private const val STATUS_MESSAGE_MS = 5_000L

        fun getInstance(): HubSessionService = service()
    }
}

/** No hub is connected and none could be connected automatically. */
class NoHubException(message: String) : Exception(message)

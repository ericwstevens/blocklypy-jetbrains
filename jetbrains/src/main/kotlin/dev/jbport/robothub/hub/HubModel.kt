package dev.jbport.robothub.hub

import dev.jbport.robothub.bridge.DeviceInfo
import dev.jbport.robothub.bridge.SlotInfo

enum class ConnectionPhase { DISCONNECTED, CONNECTING, CONNECTED }

enum class BridgeStatus { STOPPED, STARTING, RUNNING, RESTARTING, FAILED }

data class DeviceEntry(val info: DeviceInfo, val phase: ConnectionPhase) {
    val connected get() = phase == ConnectionPhase.CONNECTED
}

/** Immutable snapshot the tool window and status bar render. */
data class HubUiState(
    val bridge: BridgeStatus = BridgeStatus.STOPPED,
    val bridgeReason: String? = null,
    val scanning: Boolean = false,
    val devices: List<DeviceEntry> = emptyList(),
    val connection: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val activeDevice: DeviceInfo? = null,
    /** `connect` result info, e.g. firmware and hub type. */
    val hubInfo: List<Pair<String, String>> = emptyList(),
    val statusMessage: String? = null,
    /** HubOS program slots of the connected hub; null = not a HubOS hub (section hidden). */
    val slots: List<SlotInfo>? = null,
    /** Why the slot list could not be loaded, if it could not. */
    val slotsError: String? = null,
    /** A REPL session is running on the hub (`programState` with mode "repl"). */
    val replOpen: Boolean = false,
) {
    val isHubOs: Boolean get() = connection == ConnectionPhase.CONNECTED && activeDevice?.os.equals("hubos", ignoreCase = true)
}

/**
 * Hub list built from `scan` snapshots, `deviceFound` / `deviceLost` and `connectionState`.
 * Not thread-safe; the owner serializes access. Insertion order is kept so rows do not jump.
 */
class DeviceListModel {
    private val devices = LinkedHashMap<String, DeviceInfo>()

    var phase = ConnectionPhase.DISCONNECTED
        private set

    /** The connecting or connected hub. */
    var activeId: String? = null
        private set

    val activeDevice: DeviceInfo? get() = activeId?.let { devices[it] }

    /** Replaces the list with a `scan` result, keeping the active hub (the bridge never reports it lost). */
    fun snapshot(list: List<DeviceInfo>) {
        val active = activeDevice
        devices.keys.retainAll(list.map { it.deviceId }.toSet() + listOfNotNull(active?.deviceId))
        list.forEach { devices[it.deviceId] = it }
    }

    fun found(device: DeviceInfo) {
        devices[device.deviceId] = device
    }

    fun lost(deviceId: String?) {
        if (deviceId == null) return
        if (deviceId == activeId && phase != ConnectionPhase.DISCONNECTED) return
        devices.remove(deviceId)
    }

    /** `connectionState` notification ([state] = connecting | connected | disconnected). */
    fun connection(state: String, device: DeviceInfo?, deviceId: String?) {
        device?.let { found(it) }
        when (state) {
            "connecting" -> {
                phase = ConnectionPhase.CONNECTING
                activeId = device?.deviceId ?: deviceId
            }
            "connected" -> {
                phase = ConnectionPhase.CONNECTED
                activeId = device?.deviceId ?: deviceId
            }
            "disconnected" -> {
                phase = ConnectionPhase.DISCONNECTED
                activeId = null
            }
        }
    }

    fun clear() {
        devices.clear()
        phase = ConnectionPhase.DISCONNECTED
        activeId = null
    }

    fun entries(): List<DeviceEntry> = devices.values.map { d ->
        DeviceEntry(d, if (d.deviceId == activeId) phase else ConnectionPhase.DISCONNECTED)
    }
}

/**
 * Auto-connect to the last hub: at most one attempt per IDE session, and never after the user
 * connected or disconnected by hand (so it does not fight a manual disconnect).
 */
class AutoConnectPolicy {
    private var settled = false

    /** True (and claims the one attempt) if [seenId] should be auto-connected now. */
    @Synchronized
    fun tryClaim(enabled: Boolean, lastDeviceId: String?, seenId: String, phase: ConnectionPhase): Boolean {
        if (settled || !enabled || lastDeviceId.isNullOrBlank()) return false
        if (seenId != lastDeviceId || phase != ConnectionPhase.DISCONNECTED) return false
        settled = true
        return true
    }

    @Synchronized
    fun onManualConnect() {
        settled = true
    }

    @Synchronized
    fun onManualDisconnect() {
        settled = true
    }
}

/** Display strings shared by the tool window and the status bar. */
object HubLabels {
    fun os(d: DeviceInfo): String = when (d.os.lowercase()) {
        "pybricks" -> "Pybricks"
        "hubos" -> "HubOS"
        "mock" -> "Mock"
        "" -> "Unknown"
        else -> d.os
    }

    fun layer(d: DeviceInfo): String = when (d.layer.lowercase()) {
        "ble" -> "BLE"
        "usb" -> "USB"
        "mock" -> "Mock"
        else -> d.layer.uppercase()
    }

    fun type(d: DeviceInfo): String = "${os(d)} · ${layer(d)}"

    fun rssi(d: DeviceInfo): String? = d.rssi?.let { "$it dBm" }

    fun name(d: DeviceInfo): String = d.name.ifBlank { d.deviceId }

    fun statusText(s: HubUiState): String {
        val base = when (s.bridge) {
            BridgeStatus.FAILED -> "Bridge: failed"
            BridgeStatus.RESTARTING -> "Bridge: restarting…"
            BridgeStatus.STARTING -> "Hub: starting…"
            BridgeStatus.STOPPED -> "Hub: disconnected"
            BridgeStatus.RUNNING -> when {
                s.connection == ConnectionPhase.CONNECTED -> "${s.activeDevice?.let(::name) ?: "Hub"} ● connected"
                s.connection == ConnectionPhase.CONNECTING -> "${s.activeDevice?.let(::name) ?: "Hub"} ○ connecting…"
                s.scanning -> "Hub: scanning…"
                else -> "Hub: disconnected"
            }
        }
        val msg = s.statusMessage?.trim()?.takeIf { it.isNotEmpty() } ?: return base
        return "$base — ${if (msg.length > 40) msg.take(39) + "…" else msg}"
    }

    fun statusTooltip(s: HubUiState): String {
        val lines = mutableListOf<String>()
        when (s.bridge) {
            BridgeStatus.FAILED, BridgeStatus.RESTARTING -> lines += "Bridge: ${s.bridgeReason ?: s.bridge.name.lowercase()}"
            else -> {}
        }
        s.activeDevice?.let { d ->
            lines += "${name(d)} (${type(d)})"
            s.hubInfo.forEach { (k, v) -> lines += "$k: $v" }
        }
        s.statusMessage?.takeIf { it.isNotBlank() }?.let { lines += it }
        lines += "Click to open the LEGO Hub tool window"
        return lines.joinToString("<br>", prefix = "<html>", postfix = "</html>") { escape(it) }
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

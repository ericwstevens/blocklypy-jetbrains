package dev.jbport.robothub.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Persisted plugin settings. Mutable fields for the XML serializer; treat instances as values (copy). */
data class HubSettingsState(
    /** Blank = auto-detect (see BridgeLocator). */
    var nodePath: String = "",
    /** Blank = default bridge.js (`-Djbport.bridge.js` / `$JBPORT_BRIDGE_JS`, packaged copy in Phase 7). */
    var bridgePath: String = "",
    var autoConnectLastDevice: Boolean = true,
    /** Hidden; written on every successful connect. */
    var lastDeviceId: String = "",
    var connectionTimeoutSec: Int = 15,
    var deviceVisibilityTimeoutSec: Int = 10,
    var idleDisconnectTimeoutSec: Int = 0,
    /**
     * Run a `.py` file on save when its header says `# LEGO autostart` (upstream feature flag
     * `blocklypy-vscode.feature-flags` ▸ `autostart-on-magicheader`, IDE-side only).
     */
    var autostartOnSave: Boolean = true,
)

/** App-level settings (one bridge and one hub connection per IDE). */
@Service(Service.Level.APP)
@State(name = "RobotHubSettings", storages = [Storage("robotHub.xml")])
class HubSettings : PersistentStateComponent<HubSettingsState> {
    @Volatile private var current = HubSettingsState()

    override fun getState(): HubSettingsState = current

    override fun loadState(state: HubSettingsState) {
        current = state.copy()
    }

    fun snapshot(): HubSettingsState = current.copy()

    fun update(state: HubSettingsState) {
        current = state.copy()
    }

    fun rememberDevice(deviceId: String) {
        if (current.lastDeviceId != deviceId) current = current.copy(lastDeviceId = deviceId)
    }

    companion object {
        fun getInstance(): HubSettings = service()
    }
}

/**
 * Maps [HubSettingsState] to the upstream VS Code setting keys (`blocklypy-vscode.*`, package.json
 * `contributes.configuration`) that the bridge reads through its settings shim.
 */
object WireSettings {
    const val PREFIX = "blocklypy-vscode."
    const val AUTOCONNECT_LAST_DEVICE = PREFIX + "autoconnect-last-device"
    const val LAST_CONNECTED_DEVICE = PREFIX + "lastconnected-device-name"
    const val CONNECTION_TIMEOUT = PREFIX + "connection-timeout"
    const val DEVICE_VISIBILITY_TIMEOUT = PREFIX + "device-visibility-timeout"
    const val IDLE_DISCONNECT_TIMEOUT = PREFIX + "idle-disconnect-timeout"

    /** All wire settings, sent with `initialize`. */
    fun toWire(s: HubSettingsState): Map<String, JsonElement> = linkedMapOf(
        AUTOCONNECT_LAST_DEVICE to JsonPrimitive(s.autoConnectLastDevice),
        LAST_CONNECTED_DEVICE to JsonPrimitive(s.lastDeviceId),
        CONNECTION_TIMEOUT to JsonPrimitive(s.connectionTimeoutSec),
        DEVICE_VISIBILITY_TIMEOUT to JsonPrimitive(s.deviceVisibilityTimeoutSec),
        IDLE_DISCONNECT_TIMEOUT to JsonPrimitive(s.idleDisconnectTimeoutSec),
    )

    /** Only the wire keys whose value changed, for `settings.update`. */
    fun diff(old: HubSettingsState, new: HubSettingsState): Map<String, JsonElement> {
        val before = toWire(old)
        return toWire(new).filter { (k, v) -> before[k] != v }
    }

    /** Node or bridge.js path changes need a new bridge process. */
    fun needsRestart(old: HubSettingsState, new: HubSettingsState): Boolean =
        old.nodePath.trim() != new.nodePath.trim() || old.bridgePath.trim() != new.bridgePath.trim()
}

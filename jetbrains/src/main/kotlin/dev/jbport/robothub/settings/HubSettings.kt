package dev.jbport.robothub.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Persisted plugin settings. Mutable fields for the XML serializer; treat instances as values (copy). */
data class HubSettingsState(
    /** Blank = auto-detect Node 22+ (see BridgeLocator.resolveNode). */
    var nodePath: String = "",
    /** Blank = `-Djbport.bridge.js`, else `$JBPORT_BRIDGE_JS`, else the bundled bridge (see BridgeLocator.findBridgeScript). */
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
    /** Upstream feature flag `log-device-notification` (HubOS device notifications → the BlocklyPy log). */
    var logDeviceNotification: Boolean = false,
    /** Upstream feature flag `plot-device-notification` (device notification values → Datalog). */
    var plotDeviceNotification: Boolean = false,
    /** Upstream feature flag `log-tunnel-notification` (HubOS tunnel messages → the BlocklyPy log). */
    var logTunnelNotification: Boolean = false,
    /** Upstream `device-notification-plot-filter`: labels such as `ImuValues.yaw, Motor[A].speed`. */
    var deviceNotificationPlotFilter: String = "",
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

    /** Stores the plot filter chosen in *Choose Device Notification Fields to Plot…* (the bridge already has it). */
    fun rememberPlotFilter(filter: String) {
        if (current.deviceNotificationPlotFilter != filter) current = current.copy(deviceNotificationPlotFilter = filter)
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
    const val FEATURE_FLAGS = PREFIX + "feature-flags"
    const val DEVICE_NOTIFICATION_PLOT_FILTER = PREFIX + "device-notification-plot-filter"

    /** Upstream `FeatureFlags` (src/extension/config.ts) the IDE sets. */
    const val FLAG_AUTOSTART_ON_MAGIC_HEADER = "autostart-on-magicheader"
    const val FLAG_PLOT_DATA_FROM_STDOUT = "plot-data-from-stdout"
    const val FLAG_LOG_DEVICE_NOTIFICATION = "log-device-notification"
    const val FLAG_PLOT_DEVICE_NOTIFICATION = "plot-device-notification"
    const val FLAG_LOG_TUNNEL_NOTIFICATION = "log-tunnel-notification"

    /**
     * The `feature-flags` object. The bridge merges it over the package.json default, but every flag the IDE owns is
     * sent explicitly (`false` turns one off). `autostart-on-magicheader` is handled IDE-side (HubAutostartListener);
     * it is sent so the bridge's view matches. `plot-data-from-stdout` has no IDE setting and stays on.
     */
    fun featureFlags(s: HubSettingsState): JsonObject = JsonObject(
        linkedMapOf(
            FLAG_AUTOSTART_ON_MAGIC_HEADER to JsonPrimitive(s.autostartOnSave),
            FLAG_PLOT_DATA_FROM_STDOUT to JsonPrimitive(true),
            FLAG_LOG_DEVICE_NOTIFICATION to JsonPrimitive(s.logDeviceNotification),
            FLAG_PLOT_DEVICE_NOTIFICATION to JsonPrimitive(s.plotDeviceNotification),
            FLAG_LOG_TUNNEL_NOTIFICATION to JsonPrimitive(s.logTunnelNotification),
        ),
    )

    /** All wire settings, sent with `initialize`. */
    fun toWire(s: HubSettingsState): Map<String, JsonElement> = linkedMapOf(
        AUTOCONNECT_LAST_DEVICE to JsonPrimitive(s.autoConnectLastDevice),
        LAST_CONNECTED_DEVICE to JsonPrimitive(s.lastDeviceId),
        CONNECTION_TIMEOUT to JsonPrimitive(s.connectionTimeoutSec),
        DEVICE_VISIBILITY_TIMEOUT to JsonPrimitive(s.deviceVisibilityTimeoutSec),
        IDLE_DISCONNECT_TIMEOUT to JsonPrimitive(s.idleDisconnectTimeoutSec),
        FEATURE_FLAGS to featureFlags(s),
        DEVICE_NOTIFICATION_PLOT_FILTER to JsonPrimitive(s.deviceNotificationPlotFilter.trim()),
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

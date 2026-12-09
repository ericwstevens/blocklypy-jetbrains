package dev.jbport.robothub.settings

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireSettingsTest {
    @Test
    fun allKeysUseUpstreamNamesAndDefaults() {
        val wire = WireSettings.toWire(HubSettingsState())
        assertEquals(
            mapOf(
                "blocklypy-vscode.autoconnect-last-device" to JsonPrimitive(true),
                "blocklypy-vscode.lastconnected-device-name" to JsonPrimitive(""),
                "blocklypy-vscode.connection-timeout" to JsonPrimitive(15),
                "blocklypy-vscode.device-visibility-timeout" to JsonPrimitive(10),
                "blocklypy-vscode.idle-disconnect-timeout" to JsonPrimitive(0),
                "blocklypy-vscode.feature-flags" to JsonObject(
                    mapOf(
                        "autostart-on-magicheader" to JsonPrimitive(true),
                        "plot-data-from-stdout" to JsonPrimitive(true),
                        "log-device-notification" to JsonPrimitive(false),
                        "plot-device-notification" to JsonPrimitive(false),
                        "log-tunnel-notification" to JsonPrimitive(false),
                    ),
                ),
                "blocklypy-vscode.device-notification-plot-filter" to JsonPrimitive(""),
            ),
            wire,
        )
    }

    @Test
    fun featureFlagsAreSentAsOneObject() {
        val old = HubSettingsState()
        val new = old.copy(plotDeviceNotification = true, autostartOnSave = false, deviceNotificationPlotFilter = " ImuValues.yaw ")
        val diff = WireSettings.diff(old, new)
        assertEquals(setOf(WireSettings.FEATURE_FLAGS, WireSettings.DEVICE_NOTIFICATION_PLOT_FILTER), diff.keys)
        val flags = diff.getValue(WireSettings.FEATURE_FLAGS) as JsonObject
        assertEquals(JsonPrimitive(true), flags["plot-device-notification"])
        assertEquals(JsonPrimitive(false), flags["autostart-on-magicheader"])
        assertEquals(JsonPrimitive(false), flags["log-device-notification"])
        assertEquals(JsonPrimitive(true), flags["plot-data-from-stdout"])
        assertEquals(JsonPrimitive("ImuValues.yaw"), diff[WireSettings.DEVICE_NOTIFICATION_PLOT_FILTER])
    }

    @Test
    fun diffContainsOnlyChangedKeys() {
        val old = HubSettingsState()
        val new = old.copy(idleDisconnectTimeoutSec = 300, autoConnectLastDevice = false, nodePath = "/x/node")
        assertEquals(
            mapOf(
                WireSettings.IDLE_DISCONNECT_TIMEOUT to JsonPrimitive(300),
                WireSettings.AUTOCONNECT_LAST_DEVICE to JsonPrimitive(false),
            ),
            WireSettings.diff(old, new),
        )
        assertTrue(WireSettings.diff(old, old.copy()).isEmpty())
    }

    @Test
    fun pathChangesNeedRestart() {
        val old = HubSettingsState()
        assertTrue(WireSettings.needsRestart(old, old.copy(nodePath = "/opt/node")))
        assertTrue(WireSettings.needsRestart(old, old.copy(bridgePath = "/tmp/bridge.js")))
        assertFalse(WireSettings.needsRestart(old, old.copy(nodePath = "  ")))
        assertFalse(WireSettings.needsRestart(old, old.copy(connectionTimeoutSec = 30)))
    }
}

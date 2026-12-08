package dev.jbport.robothub.hub

import dev.jbport.robothub.bridge.DeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HubModelTest {
    private val ruby = DeviceInfo("pybricks-ble:Ruby-v1", "Ruby-v1", "pybricks-ble", "pybricks", -60, "ble")
    private val spike = DeviceInfo("hubos-usb:SPIKE", "SPIKE", "hubos-usb", "hubos", null, "usb")

    @Test
    fun foundUpdatesInPlaceAndLostRemoves() {
        val m = DeviceListModel()
        m.found(ruby)
        m.found(spike)
        m.found(ruby.copy(rssi = -40))
        assertEquals(listOf(ruby.deviceId, spike.deviceId), m.entries().map { it.info.deviceId })
        assertEquals(-40, m.entries().first().info.rssi)
        m.lost(spike.deviceId)
        assertEquals(listOf(ruby.deviceId), m.entries().map { it.info.deviceId })
    }

    @Test
    fun connectedMarkerFollowsConnectionState() {
        val m = DeviceListModel()
        m.found(ruby)
        m.found(spike)
        m.connection("connecting", ruby, ruby.deviceId)
        assertEquals(ConnectionPhase.CONNECTING, m.entries().first().phase)
        m.connection("connected", ruby, ruby.deviceId)
        assertTrue(m.entries().first().connected)
        assertFalse(m.entries()[1].connected)
        assertEquals(ruby, m.activeDevice)

        m.lost(ruby.deviceId) // the connected hub is never dropped
        assertEquals(2, m.entries().size)

        m.connection("disconnected", null, ruby.deviceId)
        assertTrue(m.entries().none { it.connected })
        assertNull(m.activeDevice)
        m.lost(ruby.deviceId)
        assertEquals(listOf(spike.deviceId), m.entries().map { it.info.deviceId })
    }

    @Test
    fun connectedDeviceAddedEvenIfNotScanned() {
        val m = DeviceListModel()
        m.connection("connected", ruby, ruby.deviceId)
        assertEquals(listOf(ruby.deviceId), m.entries().map { it.info.deviceId })
    }

    @Test
    fun snapshotReplacesListButKeepsActiveHub() {
        val m = DeviceListModel()
        m.found(ruby)
        m.found(spike)
        m.connection("connected", ruby, ruby.deviceId)
        m.snapshot(emptyList())
        assertEquals(listOf(ruby.deviceId), m.entries().map { it.info.deviceId })
        m.snapshot(listOf(spike))
        assertEquals(setOf(ruby.deviceId, spike.deviceId), m.entries().map { it.info.deviceId }.toSet())
        m.clear()
        assertTrue(m.entries().isEmpty())
        assertEquals(ConnectionPhase.DISCONNECTED, m.phase)
    }

    @Test
    fun autoConnectOncePerSession() {
        val p = AutoConnectPolicy()
        assertFalse(p.tryClaim(true, ruby.deviceId, spike.deviceId, ConnectionPhase.DISCONNECTED)) // other hub
        assertFalse(p.tryClaim(false, ruby.deviceId, ruby.deviceId, ConnectionPhase.DISCONNECTED)) // disabled
        assertFalse(p.tryClaim(true, "", ruby.deviceId, ConnectionPhase.DISCONNECTED)) // no last device
        assertFalse(p.tryClaim(true, ruby.deviceId, ruby.deviceId, ConnectionPhase.CONNECTING)) // busy
        assertTrue(p.tryClaim(true, ruby.deviceId, ruby.deviceId, ConnectionPhase.DISCONNECTED))
        assertFalse(p.tryClaim(true, ruby.deviceId, ruby.deviceId, ConnectionPhase.DISCONNECTED)) // only once
    }

    @Test
    fun autoConnectDoesNotFightManualChoice() {
        val afterDisconnect = AutoConnectPolicy().apply { onManualDisconnect() }
        assertFalse(afterDisconnect.tryClaim(true, ruby.deviceId, ruby.deviceId, ConnectionPhase.DISCONNECTED))
        val afterConnect = AutoConnectPolicy().apply { onManualConnect() }
        assertFalse(afterConnect.tryClaim(true, ruby.deviceId, ruby.deviceId, ConnectionPhase.DISCONNECTED))
    }

    @Test
    fun statusText() {
        assertEquals("Bridge: failed", HubLabels.statusText(HubUiState(bridge = BridgeStatus.FAILED)))
        assertEquals("Hub: scanning…", HubLabels.statusText(HubUiState(bridge = BridgeStatus.RUNNING, scanning = true)))
        assertEquals("Hub: disconnected", HubLabels.statusText(HubUiState(bridge = BridgeStatus.RUNNING)))
        val connected = HubUiState(bridge = BridgeStatus.RUNNING, connection = ConnectionPhase.CONNECTED, activeDevice = ruby)
        assertEquals("Ruby-v1 ● connected", HubLabels.statusText(connected))
        assertEquals("Ruby-v1 ● connected — Uploading", HubLabels.statusText(connected.copy(statusMessage = "Uploading")))
        assertEquals("Pybricks · BLE", HubLabels.type(ruby))
        assertEquals("HubOS · USB", HubLabels.type(spike))
        assertTrue(HubLabels.statusTooltip(connected.copy(hubInfo = listOf("firmware" to "v3.6"))).contains("firmware: v3.6"))
    }
}

package dev.jbport.robothub.devicenotifications

import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.DeviceNotificationField
import dev.jbport.robothub.bridge.DeviceNotificationFields
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNotificationFilterTest {
    private val sample = Json.parseToJsonElement(
        """{"filter":"ImuValues.yaw","fields":[
            {"group":"Battery","key":"batteryLevel","label":"Battery.batteryLevel","checked":false},
            {"group":"ImuValues","key":"yaw","label":"ImuValues.yaw","checked":true},
            {"group":"ImuValues","key":"pitch","label":"ImuValues.pitch","checked":false},
            {"group":"Motor[A]","key":"speed","label":"Motor[A].speed","checked":false},
            {"key":"bad"}]}""",
    )

    @Test
    fun parsesFields() {
        val r = DeviceNotificationFields.parse(sample)
        assertEquals("ImuValues.yaw", r.filter)
        assertEquals(4, r.fields.size)
        assertEquals(DeviceNotificationField("ImuValues", "yaw", "ImuValues.yaw", true), r.fields[1])
        assertEquals(DeviceNotificationFields("", emptyList()), DeviceNotificationFields.parse(Json.parseToJsonElement("""{"filter":null,"fields":[]}""")))
    }

    @Test
    fun groupsKeepUpstreamOrder() {
        val groups = DeviceNotificationFilter.groups(DeviceNotificationFields.parse(sample).fields)
        assertEquals(listOf("Battery", "ImuValues", "Motor[A]"), groups.map { it.first })
        assertEquals(listOf("yaw", "pitch"), groups[1].second.map { it.key })
    }

    @Test
    fun joinsSelectedLabels() {
        val f = DeviceNotificationFields.parse(sample).fields
        assertEquals("ImuValues.yaw, Motor[A].speed", DeviceNotificationFilter.join(listOf(f[1], f[3])))
        assertEquals("", DeviceNotificationFilter.join(emptyList()))
    }

    @Test
    fun parsesCommandNotification() {
        val e = BridgeEvent.parse("command", Json.parseToJsonElement("""{"deviceId":"hubos-usb:SPIKE","command":"promptDeviceNotificationPlotFilter"}"""))
        assertEquals(BridgeEvent.Command("hubos-usb:SPIKE", BridgeEvent.PROMPT_DEVICE_NOTIFICATION_PLOT_FILTER), e)
        assertTrue(BridgeEvent.parse("command", Json.parseToJsonElement("{}")) is BridgeEvent.Unknown)
    }
}

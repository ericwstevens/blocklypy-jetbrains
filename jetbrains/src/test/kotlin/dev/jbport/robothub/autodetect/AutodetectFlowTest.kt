package dev.jbport.robothub.autodetect

import dev.jbport.robothub.bridge.AutodetectResult
import dev.jbport.robothub.bridge.HubTypeRef
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutodetectFlowTest {
    private val full = AutodetectResult.parse(Json.parseToJsonElement(
        """{"hubName":"Ruby","hubType":{"hubType":"PrimeHub","label":"SPIKE Prime Hub"},
           "devices":[{"port":"A","variable":"motor_a","init":"Motor(Port.A)","description":"M","portType":48,"isMotor":true}],
           "sizing":{"hubType":"SPIKE Prime Hub","wheelDiameter":56,"axleTrack":104,"wheelPorts":"AB","devices":[{"port":"A","description":"M"}]},
           "hubTypes":[{"hubType":"EssentialHub","label":"SPIKE Essential Hub"},{"hubType":"PrimeHub","label":"SPIKE Prime Hub"}]}""",
    ))

    @Test
    fun sizingShowsThePage() {
        val step = AutodetectFlow.firstStep(full) as AutodetectStep.ShowSizingPage
        assertEquals("PrimeHub", step.hubType)
        assertEquals("initialize", step.initialize["command"]!!.jsonPrimitive.content)
        assertEquals("AB", step.initialize["wheelPorts"]!!.jsonPrimitive.content)
        assertEquals("SPIKE Prime Hub", step.initialize["hubType"]!!.jsonPrimitive.content)
    }

    @Test
    fun noSizingGoesStraightToTemplate_noHubTypeAsks() {
        assertEquals(AutodetectStep.CreateTemplate("PrimeHub"), AutodetectFlow.firstStep(full.copy(sizing = null)))
        val empty = AutodetectResult.parse(Json.parseToJsonElement("""{"hubName":null,"hubType":null,"devices":[],"sizing":null,"hubTypes":[{"hubType":"CityHub","label":"City Hub"}]}"""))
        assertEquals(AutodetectStep.PickHubType(listOf(HubTypeRef("CityHub", "City Hub"))), AutodetectFlow.firstStep(empty))
    }

    @Test
    fun pageMessages() {
        fun parse(s: String) = AutodetectFlow.parsePageMessage(Json.parseToJsonElement(s))
        assertEquals(SizingAnswer.Submit(62.4, 120.0), parse("""{"command":"submit","wheelDiameter":62.4,"axleTrack":120}"""))
        assertEquals(SizingAnswer.Cancel, parse("""{"command":"cancel"}"""))
        assertEquals(SizingAnswer.Cancel, parse("""{"command":"submit","wheelDiameter":0,"axleTrack":120}"""))
        assertNull(parse("""{"command":"webviewReady"}"""))
    }

    @Test
    fun templateParams() {
        val submitted = AutodetectFlow.templateParams("PrimeHub", full.devices, SizingAnswer.Submit(62.4, 120.0), "/proj")
        assertEquals(Json.parseToJsonElement("""{"hubType":"PrimeHub","devices":${full.devices},"wheelDiameter":62.4,"axleTrack":120.0,"targetDir":"/proj"}"""), submitted)
        val cancelled = AutodetectFlow.templateParams("CityHub", JsonArray(emptyList()), SizingAnswer.Cancel, "/proj")
        assertEquals(JsonObject(mapOf("hubType" to Json.parseToJsonElement("\"CityHub\""), "targetDir" to Json.parseToJsonElement("\"/proj\""))), cancelled)
        assertFalse("wheelDiameter" in cancelled)
    }

    @Test
    fun errorMessages() {
        assertTrue(AutodetectFlow.errorMessage(RpcException(RpcErrorCodes.NOT_CONNECTED, "x")).startsWith("Connect to a hub"))
        assertTrue(AutodetectFlow.errorMessage(RpcException(RpcErrorCodes.NOT_SUPPORTED, "x")).contains("Pybricks hub with a REPL"))
        assertTrue(AutodetectFlow.errorMessage(RpcException(RpcErrorCodes.INTERNAL_ERROR, "boom")).endsWith("boom"))
    }
}

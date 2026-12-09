package dev.jbport.robothub.datalog

import dev.jbport.robothub.bridge.BridgeEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlotMessagesTest {
    @Test
    fun nullBecomesNaN() {
        assertEquals("{\"command\":\"addData\",\"row\":[0.105,8.29,0.407,NaN]}", PlotMessages.addData(listOf(0.105, 8.29, 0.407, null)))
        assertEquals("[1,-2,NaN,Infinity,-Infinity,1.0E-5,1.5]", PlotMessages.row(listOf(1.0, -2.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e-5, 1.5)))
    }

    @Test
    fun setHeadersChartTypeKeyFollowsContract() {
        val keep = PlotMessages.setHeaders(listOf("timestamp", "a"), listOf(listOf(0.0, null)))
        assertEquals("{\"command\":\"setHeaders\",\"cols\":[\"timestamp\",\"a\"],\"rows\":[[0,NaN]]}", keep)
        assertFalse("absent key keeps the mode", keep.contains("chartType"))
        assertTrue(PlotMessages.setHeaders(listOf("t"), emptyList(), ChartTypeChange.TOGGLE).endsWith(",\"chartType\":null}"))
        assertTrue(PlotMessages.setHeaders(listOf("t"), emptyList(), ChartTypeChange.BAR).endsWith(",\"chartType\":\"bar\"}"))
    }

    @Test
    fun withoutMissingValuesTheExpressionIsJson() {
        val js = PlotMessages.setHeaders(listOf("timestamp", "speed range:-100..100", "</script> "), listOf(listOf(0.1, 2.0, 3.0)))
        assertFalse(js.contains("<"))
        val o = Json.parseToJsonElement(js) as JsonObject
        assertEquals("</script> ", o["cols"]!!.jsonArray[2].jsonPrimitive.content)
        assertEquals(3, o["rows"]!!.jsonArray[0].jsonArray.size)
    }

    @Test
    fun forwardsPlotNotifications() {
        val start = BridgeEvent.parse("plot", Json.parseToJsonElement("""{"kind":"start","columns":["timestamp","v"],"rows":[[0,null]]}""")) as BridgeEvent.Plot
        assertEquals(PlotMessages.setHeaders(listOf("timestamp", "v"), listOf(listOf(0.0, null))), PlotMessages.forPlotEvent(start))
        val data = BridgeEvent.parse("plot", Json.parseToJsonElement("""{"kind":"data","row":[0.1,null]}""")) as BridgeEvent.Plot
        assertEquals("{\"command\":\"addData\",\"row\":[0.1,NaN]}", PlotMessages.forPlotEvent(data))
        assertNull(PlotMessages.forPlotEvent(BridgeEvent.Plot(null, "end", null, null, null)))
    }

    @Test
    fun parsesDatalogFile() {
        val e = BridgeEvent.parse("datalogFile", Json.parseToJsonElement("""{"deviceId":"x","path":"/p/datalog.csv","streaming":true,"rows":12}"""))
        assertEquals(BridgeEvent.DatalogFile("x", "/p/datalog.csv", true, 12), e)
    }
}

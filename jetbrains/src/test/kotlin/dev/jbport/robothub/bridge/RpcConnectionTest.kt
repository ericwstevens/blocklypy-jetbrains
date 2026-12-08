package dev.jbport.robothub.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.concurrent.CopyOnWriteArrayList

class RpcConnectionTest {
    private lateinit var scope: CoroutineScope
    private lateinit var conn: RpcConnection
    private lateinit var bridgeOut: OutputStream // bridge → IDE
    private lateinit var bridgeIn: BufferedReader // IDE → bridge
    private val notifications = CopyOnWriteArrayList<Pair<String, String>>()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val toIde = Pipe.open()
        val toBridge = Pipe.open()
        bridgeOut = Channels.newOutputStream(toIde.sink())
        bridgeIn = Channels.newInputStream(toBridge.source()).bufferedReader()
        conn = RpcConnection(
            Channels.newInputStream(toIde.source()),
            Channels.newOutputStream(toBridge.sink()),
            scope,
            onRequest = { method, params ->
                when (method) {
                    "editor.saveAll" -> JsonObject(emptyMap())
                    "echo" -> params!!
                    "fail" -> throw RpcException(RpcErrorCodes.INVALID_PARAMS, "bad", JsonPrimitive(7))
                    "crash" -> error("boom")
                    else -> throw RpcException(RpcErrorCodes.METHOD_NOT_FOUND, "$method?")
                }
            },
            onNotification = { method, params -> notifications += method to params.asObject().str("text").orEmpty() },
        ).start()
    }

    @After
    fun tearDown() {
        conn.close()
        bridgeOut.close()
        scope.cancel()
    }

    private fun bridgeWrite(raw: String) {
        bridgeOut.write(raw.toByteArray(Charsets.UTF_8))
        bridgeOut.flush()
    }

    private suspend fun bridgeRead(): JsonObject =
        Json.parseToJsonElement(runInterruptible(Dispatchers.IO) { bridgeIn.readLine() }).jsonObject

    private fun JsonObject.id() = this["id"]!!.jsonPrimitive

    private suspend fun waitUntil(cond: () -> Boolean) {
        withTimeout(5_000) { while (!cond()) kotlinx.coroutines.delay(10) }
    }

    @Test
    fun framingHandlesPartialLinesCrLfAndOrder() = runBlocking {
        bridgeWrite("""{"jsonrpc":"2.0","method":"stdout","par""")
        kotlinx.coroutines.delay(50)
        bridgeWrite("""ams":{"deviceId":null,"text":"a"}}""" + "\r\n" + """{"jsonrpc":"2.0","method":"stdout","params":{"text":"b"}}""" + "\n")
        bridgeWrite("not json\n")
        bridgeWrite("""{"jsonrpc":"2.0","method":"stderr","params":{"text":"c"}}""" + "\n")
        waitUntil { notifications.size == 3 }
        assertEquals(listOf("stdout" to "a", "stdout" to "b", "stderr" to "c"), notifications.toList())
    }

    @Test
    fun outOfOrderResponses() = runBlocking {
        val a = async { conn.request("ping", JsonObject(emptyMap())) }
        val b = async { conn.request("scan", JsonObject(emptyMap())) }
        val r1 = bridgeRead()
        val r2 = bridgeRead()
        val byMethod = listOf(r1, r2).associateBy { it["method"]!!.jsonPrimitive.content }
        val idA = byMethod.getValue("ping").id()
        val idB = byMethod.getValue("scan").id()
        assertTrue(idA.isString.not() && idB.isString.not())
        bridgeWrite("""{"jsonrpc":"2.0","id":$idB,"result":{"r":"b"}}""" + "\n")
        bridgeWrite("""{"jsonrpc":"2.0","id":$idA,"result":{"r":"a"}}""" + "\n")
        assertEquals("a", a.await().asObject().str("r"))
        assertEquals("b", b.await().asObject().str("r"))
    }

    @Test
    fun bridgeRequestAnsweredWhileIdeRequestPending() = runBlocking {
        val run = async { conn.request("compileAndRun", buildJsonObject { put("file", "/p/main.py") }) }
        val req = bridgeRead()
        assertEquals("compileAndRun", req["method"]!!.jsonPrimitive.content)
        bridgeWrite("""{"jsonrpc":"2.0","id":"b-1","method":"editor.saveAll","params":{}}""" + "\n")
        val saveReply = bridgeRead()
        assertEquals("b-1", saveReply.id().content)
        assertEquals(JsonObject(emptyMap()), saveReply["result"])
        assertTrue(run.isActive)

        bridgeWrite("""{"jsonrpc":"2.0","id":"b-2","method":"fail","params":{}}""" + "\n")
        val failReply = bridgeRead()["error"]!!.jsonObject
        assertEquals(RpcErrorCodes.INVALID_PARAMS, failReply.int("code"))
        assertEquals(7, failReply.int("data"))
        bridgeWrite("""{"jsonrpc":"2.0","id":"b-3","method":"crash"}""" + "\n")
        assertEquals(RpcErrorCodes.INTERNAL_ERROR, bridgeRead()["error"]!!.jsonObject.int("code"))
        bridgeWrite("""{"jsonrpc":"2.0","id":"b-4","method":"nope"}""" + "\n")
        assertEquals(RpcErrorCodes.METHOD_NOT_FOUND, bridgeRead()["error"]!!.jsonObject.int("code"))

        bridgeWrite("""{"jsonrpc":"2.0","id":${req.id()},"result":{"size":12}}""" + "\n")
        assertEquals(12, run.await().asObject().int("size"))
    }

    @Test
    fun errorResponsesMapToRpcException() = runBlocking {
        val r = async { runCatching { conn.request("connect", JsonObject(emptyMap())) } }
        val req = bridgeRead()
        bridgeWrite("""{"jsonrpc":"2.0","id":${req.id()},"error":{"code":-32010,"message":"hub not found","data":{"deviceId":"x"}}}""" + "\n")
        val e = r.await().exceptionOrNull() as RpcException
        assertEquals(RpcErrorCodes.HUB_NOT_FOUND, e.code)
        assertEquals("hub not found", e.message)
        assertEquals("x", e.data.asObject().str("deviceId"))
    }

    @Test
    fun timeoutThenLateResponseIsIgnored() = runBlocking {
        try {
            conn.request("ping", JsonObject(emptyMap()), timeoutMs = 200)
            fail("expected timeout")
        } catch (e: RpcException) {
            assertEquals(RpcErrorCodes.TIMEOUT, e.code)
        }
        val req = bridgeRead()
        bridgeWrite("""{"jsonrpc":"2.0","id":${req.id()},"result":{}}""" + "\n")
        // the connection keeps working
        val next = async { conn.request("ping", JsonObject(emptyMap())) }
        val req2 = bridgeRead()
        bridgeWrite("""{"jsonrpc":"2.0","id":${req2.id()},"result":{"pong":true}}""" + "\n")
        assertEquals(true, next.await().asObject().bool("pong"))
    }

    @Test
    fun eofCancelsPendingRequests() = runBlocking {
        val r = async { runCatching { conn.request("stop", JsonObject(emptyMap())) } }
        bridgeRead()
        bridgeOut.close()
        val e = r.await().exceptionOrNull() as RpcException
        assertEquals(RpcErrorCodes.CANCELLED, e.code)
        withTimeout(2_000) { conn.closed.await() }
    }

    @Test
    fun parsesNotifications() {
        val ev = BridgeEvent.parse(
            "connectionState",
            Json.parseToJsonElement(
                """{"deviceId":"mock:A","state":"connected","device":{"deviceId":"mock:A","name":"A","deviceType":"mock","os":"mock","rssi":null,"layer":"mock"}}""",
            ),
        ) as BridgeEvent.ConnectionState
        assertEquals("connected", ev.state)
        assertNull(ev.device!!.rssi)
        val plot = BridgeEvent.parse("plot", Json.parseToJsonElement("""{"deviceId":null,"kind":"start","columns":["t","x"],"rows":[[1,2.5]]}""")) as BridgeEvent.Plot
        assertEquals(listOf(listOf(1.0, 2.5)), plot.rows)
    }
}

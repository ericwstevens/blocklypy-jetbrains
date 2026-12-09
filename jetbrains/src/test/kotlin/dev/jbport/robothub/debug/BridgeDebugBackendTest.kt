package dev.jbport.robothub.debug

import dev.jbport.robothub.bridge.BridgeApi
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.RpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** [BridgeDebugBackend] against a scripted bridge on a pipe pair (wire format of docs/rpc-protocol.md §4 Debugging). */
class BridgeDebugBackendTest {
    private lateinit var scope: CoroutineScope
    private lateinit var conn: RpcConnection
    private lateinit var bridgeOut: OutputStream
    private val requests = CopyOnWriteArrayList<JsonObject>()
    /** method → raw JSON-RPC `result` or `error` member (without braces). */
    private val replies = mutableMapOf<String, String>()
    private val bridgeEvents = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 64)
    private val running = MutableStateFlow(true)
    private lateinit var backend: BridgeDebugBackend
    private val received = CopyOnWriteArrayList<DebugEvent>()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val toIde = Pipe.open()
        val toBridge = Pipe.open()
        bridgeOut = Channels.newOutputStream(toIde.sink())
        val bridgeIn = Channels.newInputStream(toBridge.source()).bufferedReader()
        conn = RpcConnection(Channels.newInputStream(toIde.source()), Channels.newOutputStream(toBridge.sink()), scope).start()
        scope.launch(Dispatchers.IO) {
            while (true) {
                val line = bridgeIn.readLine() ?: break
                val msg = Json.parseToJsonElement(line).jsonObject
                requests += msg
                val method = msg["method"]!!.jsonPrimitive.content
                val reply = replies[method] ?: "\"result\":{}"
                write("""{"jsonrpc":"2.0","id":${msg["id"]},$reply}""")
            }
        }
        val api = BridgeApi(conn)
        backend = BridgeDebugBackend({ api }, bridgeEvents, running)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { backend.events.collect { received += it } }
    }

    @After
    fun tearDown() {
        conn.close()
        bridgeOut.close()
        scope.cancel()
    }

    private fun write(line: String) {
        synchronized(bridgeOut) {
            bridgeOut.write((line + "\n").toByteArray())
            bridgeOut.flush()
        }
    }

    private fun params(i: Int): JsonObject = requests[i]["params"]!!.jsonObject

    private fun event(method: String, params: String) = BridgeEvent.parse(method, Json.parseToJsonElement(params))

    private suspend fun waitFor(count: Int) = withTimeout(5_000) { while (received.size < count) delay(10) }

    @Test
    fun startSendsBreakpointsAndDocuments() = runBlocking {
        replies["debug.start"] = "\"result\":{\"sessionId\":1}"
        backend.start(
            Path.of("/proj/main.py"),
            listOf(SourceDocument(Path.of("/proj/main.py"), "print(1)\n")),
            mapOf(Path.of("/proj/main.py") to listOf(4, 6)),
            stopOnEntry = true,
        )
        val p = params(0)
        assertEquals("debug.start", requests[0]["method"]!!.jsonPrimitive.content)
        assertEquals(
            Json.parseToJsonElement(
                """{"file":"/proj/main.py","documents":[{"path":"/proj/main.py","text":"print(1)\n"}],
                   "breakpoints":[{"file":"/proj/main.py","lines":[4,6]}],"stopOnEntry":true}""",
            ),
            p,
        )
    }

    @Test
    fun commandsUseDebugMethods() = runBlocking {
        replies["debug.setBreakpoints"] = "\"result\":{\"breakpoints\":[{\"line\":3,\"verified\":true},{\"line\":5,\"verified\":false}]}"
        replies["debug.setVariable"] =
            "\"result\":{\"variable\":{\"name\":\"xs\",\"value\":\"[1, 2]\",\"type\":\"list\",\"children\":[{\"name\":\"0\",\"value\":\"1\",\"type\":\"int\"}]}}"
        assertEquals(listOf(BreakpointState(3, true), BreakpointState(5, false)), backend.setBreakpoints(Path.of("/p/a.py"), listOf(3, 5)))
        backend.resume()
        backend.step()
        backend.pause()
        val v = backend.setVariable("xs", "[1, 2]")
        backend.stop()
        assertEquals(DebugVariable("xs", "[1, 2]", "list", listOf(DebugVariable("0", "1", "int"))), v)
        assertEquals(
            listOf("debug.setBreakpoints", "debug.continue", "debug.step", "debug.pause", "debug.setVariable", "debug.stop"),
            requests.map { it["method"]!!.jsonPrimitive.content },
        )
        assertEquals(Json.parseToJsonElement("""{"file":"/p/a.py","lines":[3,5]}"""), params(0))
        assertEquals(Json.parseToJsonElement("""{"name":"xs","value":"[1, 2]"}"""), params(4))
    }

    @Test
    fun errorsMapToKinds() = runBlocking {
        val cases = mapOf(
            -32011 to DebugBackendException.Kind.NOT_CONNECTED,
            -32013 to DebugBackendException.Kind.NOT_SUPPORTED,
            -32003 to DebugBackendException.Kind.BUSY,
            -32020 to DebugBackendException.Kind.COMPILE_ERROR,
            -32015 to DebugBackendException.Kind.NO_SESSION,
            -32601 to DebugBackendException.Kind.NOT_SUPPORTED,
        )
        for ((code, kind) in cases) {
            replies["debug.start"] = "\"error\":{\"code\":$code,\"message\":\"nope\"}"
            try {
                backend.start(Path.of("/proj/main.py"), emptyList(), emptyMap(), false)
                fail("expected $kind")
            } catch (e: DebugBackendException) {
                assertEquals(kind, e.kind)
            }
        }
        // A failed start is not a session: a disconnect does not end anything.
        bridgeEvents.emit(event("connectionState", """{"deviceId":null,"state":"disconnected","device":null}"""))
        delay(100)
        assertTrue(received.isEmpty())
    }

    @Test
    fun notificationsBecomeEventsAndOtherSessionsAreDropped() = runBlocking {
        replies["debug.start"] = "\"result\":{\"sessionId\":2}"
        bridgeEvents.emit(event("debug.breakpointLines", """{"deviceId":"d","file":"/proj/./main.py","lines":[1,2,4]}"""))
        backend.start(Path.of("/proj/main.py"), emptyList(), emptyMap(), false)
        bridgeEvents.emit(event("debug.breakpoints", """{"deviceId":"d","file":"/proj/main.py","breakpoints":[{"line":4,"verified":true}]}"""))
        bridgeEvents.emit(
            event(
                "debug.stopped",
                """{"deviceId":"d","sessionId":1,"reason":"step","file":"/proj/main.py","line":2,"variables":[]}""",
            ),
        )
        bridgeEvents.emit(
            event(
                "debug.stopped",
                """{"deviceId":"d","sessionId":2,"reason":"breakpoint","file":"/proj/main.py","line":4,
                   "variables":[{"name":"i","value":"3","type":"int"}]}""",
            ),
        )
        bridgeEvents.emit(event("debug.terminated", """{"deviceId":"d","sessionId":1,"reason":"finished"}"""))
        bridgeEvents.emit(event("debug.terminated", """{"deviceId":"d","sessionId":2,"reason":"error"}"""))
        waitFor(4)
        // After the end: no stop, and neither a disconnect nor a bridge restart adds a second Terminated.
        bridgeEvents.emit(
            event("debug.stopped", """{"deviceId":"d","sessionId":2,"reason":"step","file":"/proj/main.py","line":5,"variables":[]}"""),
        )
        bridgeEvents.emit(event("connectionState", """{"deviceId":"d","state":"disconnected","device":null}"""))
        running.value = false
        delay(200)
        val main = Path.of("/proj/main.py")
        assertEquals(
            listOf(
                DebugEvent.BreakpointLines(main, setOf(1, 2, 4)),
                DebugEvent.Breakpoints(main, listOf(BreakpointState(4, true))),
                DebugEvent.Stopped(StopReason.BREAKPOINT, main, 4, listOf(DebugVariable("i", "3", "int"))),
                DebugEvent.Terminated(TerminateReason.ERROR),
            ),
            received.toList(),
        )
    }

    @Test
    fun hubDisconnectOrBridgeRestartEndsTheSession() = runBlocking {
        replies["debug.start"] = "\"result\":{\"sessionId\":1}"
        backend.start(Path.of("/proj/main.py"), emptyList(), emptyMap(), false)
        bridgeEvents.emit(event("connectionState", """{"deviceId":"d","state":"disconnected","device":null}"""))
        waitFor(1)
        assertEquals(DebugEvent.Terminated(TerminateReason.DISCONNECTED), received[0])

        backend.start(Path.of("/proj/main.py"), emptyList(), emptyMap(), false)
        running.value = false
        waitFor(2)
        assertEquals(DebugEvent.Terminated(TerminateReason.DISCONNECTED), received[1])
    }
}

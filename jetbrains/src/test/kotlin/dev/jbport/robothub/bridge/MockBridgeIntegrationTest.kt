package dev.jbport.robothub.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Full session against `node dist/bridge.js --mock` (scripted mock hub, no Bluetooth). */
class MockBridgeIntegrationTest {
    @Test
    fun mockSession() {
        val root = File(System.getProperty("jbport.repo.root") ?: "..").absoluteFile
        val script = File(root, "dist/bridge.js")
        val program = File(root, "tools/hw-tests/hello.py")
        val node = BridgeLocator.findNode()
        assumeTrue("node not found", node != null)
        assumeTrue("dist/bridge.js missing (npm run build:bridge)", script.isFile)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = CopyOnWriteArrayList<BridgeEvent>()
        val bridgeRequests = CopyOnWriteArrayList<String>()
        val stderr = CopyOnWriteArrayList<String>()
        val proc = BridgeProcess.start(
            node!!, script, listOf("--mock"), scope,
            env = mapOf("BLOCKLYPY_BRIDGE_MOCK" to "1"),
            onRequest = { method, _ ->
                bridgeRequests += method
                when (method) {
                    "fs.read" -> buildJsonObject { put("text", JsonNull) }
                    "ui.quickPick" -> buildJsonObject { put("index", 0) }
                    else -> JsonObject(emptyMap())
                }
            },
            onNotification = { m, p -> events += BridgeEvent.parse(m, p) },
            onStderr = { stderr += it },
        )
        try {
            runBlocking {
                withTimeout(90_000) {
                    val api = proc.api
                    val init = api.initialize(listOf(root.path), clientName = "test")
                    assertEquals(PROTOCOL_VERSION, init.protocolVersion)
                    assertTrue(init.methods.contains("compileAndRun"))

                    val scan = api.scan("start", 10_000)
                    val device = scan.devices.firstOrNull()
                        ?: waitFor(events) { it is BridgeEvent.DeviceFound }.let { (it as BridgeEvent.DeviceFound).device }

                    val connected = api.connect(device.deviceId)
                    assertEquals(device.deviceId, connected.device?.deviceId)
                    waitFor(events) { it is BridgeEvent.ConnectionState && it.state == "connected" }

                    val text = program.readText() + "\n# unsaved buffer\n"
                    val run = api.compileAndRun(program.path, documents = listOf(DocumentText(program.path, text)))
                    assertTrue("size ${run.size}", (run.size ?: 0) > 0)
                    val end = waitFor(events) { it is BridgeEvent.ProgramState && it.state in setOf("finished", "error") }
                    assertEquals("finished", (end as BridgeEvent.ProgramState).state)
                    delay(500) // trailing stdout
                    val out = events.filterIsInstance<BridgeEvent.Stdout>().joinToString("") { it.text }
                    assertTrue("stdout: $out", out.contains("[mock hub] program finished"))

                    api.disconnect()
                    assertEquals(0, proc.shutdown())
                }
            }
        } catch (e: Throwable) {
            throw AssertionError("mock session failed; bridge requests $bridgeRequests; stderr:\n${stderr.takeLast(30).joinToString("\n")}", e)
        } finally {
            if (proc.process.isAlive) proc.destroy()
            scope.cancel()
        }
    }

    private suspend fun waitFor(events: List<BridgeEvent>, pred: (BridgeEvent) -> Boolean): BridgeEvent {
        while (true) {
            events.firstOrNull(pred)?.let { return it }
            delay(50)
        }
    }
}

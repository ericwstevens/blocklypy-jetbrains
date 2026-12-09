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
    private val root = File(System.getProperty("jbport.repo.root") ?: "..").absoluteFile

    @Test
    fun mockSession() = session("1") { api, events ->
        val program = File(root, "tools/hw-tests/hello.py")
        val text = program.readText() + "\n# unsaved buffer\n"
        val run = api.compileAndRun(program.path, documents = listOf(DocumentText(program.path, text)))
        assertTrue("size ${run.size}", (run.size ?: 0) > 0)
        val end = waitFor(events) { it is BridgeEvent.ProgramState && it.state in setOf("finished", "error") }
        assertEquals("finished", (end as BridgeEvent.ProgramState).state)
        delay(500) // trailing stdout
        val out = events.filterIsInstance<BridgeEvent.Stdout>().joinToString("") { it.text }
        assertTrue("stdout: $out", out.contains("[mock hub] program finished"))
        val notSupported = runCatching { api.slotsList() }.exceptionOrNull() as? RpcException
        assertEquals(RpcErrorCodes.NOT_SUPPORTED, notSupported?.code)
    }

    /** Multi-file program whose traceback spans two files: `diagnostic` + `programState: error`, 1-based line. */
    @Test
    fun mockTraceback() = session("1") { api, events ->
        val program = File(root, "tools/hw-tests/multi/fail.py")
        assumeTrue("fixture missing", program.isFile)
        api.compileAndRun(program.path, documents = emptyList())
        val end = waitFor(events) { it is BridgeEvent.ProgramState && it.state in setOf("finished", "error") } as BridgeEvent.ProgramState
        assertEquals("error", end.state)
        val diag = events.filterIsInstance<BridgeEvent.Diagnostic>().mapNotNull { it.diagnostic }.last()
        assertTrue("diagnostic $diag", diag.message.contains("ValueError"))
        val out = events.filterIsInstance<BridgeEvent.Stdout>().joinToString("") { it.text }
        val frames = out.lines().mapNotNull { dev.jbport.robothub.run.TracebackLinks.parse(it) }
        assertTrue("traceback frames in: $out", frames.isNotEmpty())
        // Every frame resolves against the run file's directory.
        frames.forEach { f ->
            val resolved = dev.jbport.robothub.run.TracebackLinks.resolve(f.name, program.toPath(), listOf(root.toPath())) { it.toFile().isFile }
            assertTrue("unresolved frame ${f.name}", resolved != null)
        }
        assertTrue("absolute ${diag.file}", File(diag.file).isAbsolute)
        assertTrue("diagnostic file ${diag.file}", File(diag.file).isFile)
        assertEquals(File(program.parentFile, "fail.py").canonicalPath, File(diag.file).canonicalPath)
        assertEquals(9, diag.line)
    }

    @Test
    fun mockHubOsSlots() = session("hubos") { api, events ->
        val program = File(root, "tools/hw-tests/hello.py")
        val run = api.compileAndRun(program.path, slot = 3, documents = emptyList())
        assertEquals(3, run.slot)
        waitFor(events) { it is BridgeEvent.ProgramState && it.state in setOf("finished", "error") }
        var slots = api.slotsList()
        assertEquals(20, slots.size)
        assertTrue(slots.first { it.slot == 3 }.used)
        api.slotsMove(3, 7)
        slots = api.slotsList()
        assertTrue(slots.first { it.slot == 7 }.used)
        api.slotsClear(7)
        api.slotsClear(null)
        assertTrue(api.slotsList().none { it.used })
    }

    /** REPL round trip and stdin without a program; skipped until the bridge implements them. */
    @Test
    fun mockReplAndStdin() = session("1") { api, events ->
        assumeTrue("bridge has no repl.open yet", "repl.open" in methods)
        api.replOpen()
        waitFor(events) { it is BridgeEvent.ProgramState && it.isRepl && it.state == "running" }
        val before = events.size
        api.replWrite("1+1\n")
        while (events.drop(before).none { it is BridgeEvent.Stdout }) delay(50)
        api.replClose()
        waitFor(events) { it is BridgeEvent.ProgramState && it.isRepl && it.state in setOf("finished", "error") }
        if ("stdin.write" in methods) {
            val notRunning = runCatching { api.stdinWrite("x\n") }.exceptionOrNull() as? RpcException
            assertEquals(RpcErrorCodes.NOT_RUNNING, notRunning?.code)
        }
    }

    /** Datalog (`plot.get` with a missing value → NaN in the page message) and autodetect → template file. */
    @Test
    fun mockPlotAndAutodetect() = session("1") { api, events ->
        assumeTrue("bridge has no plot.get/autodetect yet", "plot.get" in methods && "autodetect" in methods)
        val dir = kotlin.io.path.createTempDirectory("jbport-datalog").toFile()
        try {
            val program = File(dir, "plot.py").apply {
                writeText("print(\"plot: start temperature, humidity\")\nprint(\"plot: 22.5, 45\")\nprint('plot: temperature: 23.0')\nprint(\"plot: 24, 47\")\n")
            }
            api.compileAndRun(program.path, documents = emptyList())
            waitFor(events) { it is BridgeEvent.ProgramState && it.state in setOf("finished", "error") }
            delay(300)
            val snapshot = api.plotGet()
            assertEquals(listOf("timestamp", "temperature", "humidity"), snapshot.columns)
            assertTrue("a missing value in ${snapshot.rows}", snapshot.rows.any { r -> r.any { it == null } })
            assertTrue(dev.jbport.robothub.datalog.PlotMessages.setHeaders(snapshot).contains("NaN"))
            assertTrue(events.any { it is BridgeEvent.Plot && it.kind == "data" })

            val detected = api.autodetect()
            val step = dev.jbport.robothub.autodetect.AutodetectFlow.firstStep(detected)
            assertTrue("step $step", step is dev.jbport.robothub.autodetect.AutodetectStep.ShowSizingPage)
            val params = dev.jbport.robothub.autodetect.AutodetectFlow.templateParams(
                detected.hubType?.hubType, detected.devices, dev.jbport.robothub.autodetect.SizingAnswer.Submit(62.4, 120.0), dir.path,
            )
            val created = api.autodetectCreateTemplate(params)
            assertEquals(File(dir, "main.py").path, created.path)
            assertTrue(File(created.path!!).readText().contains("wheel_diameter=62.4, axle_track=120"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** `deviceNotifications.*` on the mock (no packets yet → `fields: []`), the feature flags and the filter round trip. */
    @Test
    fun mockDeviceNotifications() = session("1") { api, _ ->
        assumeTrue("bridge has no deviceNotifications.* yet", "deviceNotifications.fields" in methods)
        val state = dev.jbport.robothub.settings.HubSettingsState(plotDeviceNotification = true, logDeviceNotification = true)
        api.updateSettings(mapOf(dev.jbport.robothub.settings.WireSettings.FEATURE_FLAGS to dev.jbport.robothub.settings.WireSettings.featureFlags(state)))
        val empty = api.deviceNotificationsFields()
        assertEquals(emptyList<DeviceNotificationField>(), empty.fields)
        api.deviceNotificationsSetFilter("ImuValues.yaw, Motor[A].speed")
        assertEquals("ImuValues.yaw, Motor[A].speed", api.deviceNotificationsFields().filter)
        api.deviceNotificationsSetFilter("")
        assertEquals("", api.deviceNotificationsFields().filter)
    }

    private var methods: List<String> = emptyList()

    private fun session(mock: String, block: suspend (BridgeApi, List<BridgeEvent>) -> Unit) {
        val script = File(root, "dist/bridge.js")
        val node = BridgeLocator.findNode()
        assumeTrue("node not found", node != null)
        assumeTrue("dist/bridge.js missing (npm run build:bridge)", script.isFile)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = CopyOnWriteArrayList<BridgeEvent>()
        val bridgeRequests = CopyOnWriteArrayList<String>()
        val stderr = CopyOnWriteArrayList<String>()
        val proc = BridgeProcess.start(
            node!!, script, listOf(if (mock == "1") "--mock" else "--mock=$mock"), scope,
            env = mapOf("BLOCKLYPY_BRIDGE_MOCK" to mock),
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
                    methods = init.methods

                    val scan = api.scan("start", 10_000)
                    val device = scan.devices.firstOrNull()
                        ?: waitFor(events) { it is BridgeEvent.DeviceFound }.let { (it as BridgeEvent.DeviceFound).device }

                    val connected = api.connect(device.deviceId)
                    assertEquals(device.deviceId, connected.device?.deviceId)
                    waitFor(events) { it is BridgeEvent.ConnectionState && it.state == "connected" }

                    block(api, events)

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

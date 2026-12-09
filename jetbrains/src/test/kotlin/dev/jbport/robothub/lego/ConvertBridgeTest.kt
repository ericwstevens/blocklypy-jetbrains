package dev.jbport.robothub.lego

import dev.jbport.robothub.bridge.BridgeLocator
import dev.jbport.robothub.bridge.BridgeProcess
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** `convert` / `analyzeImports` through the real bridge (`node dist/bridge.js --mock`; no hub needed). */
class ConvertBridgeTest {
    private val root = File(System.getProperty("jbport.repo.root") ?: "..").absoluteFile
    private val testData = File(root, "jetbrains/src/test/testData")

    @Test
    fun convertsBothFixtures() = withBridge { api ->
        val spike = api.convert(File(testData, "hello.llsp3").path)
        assertEquals(listOf("preview", "pseudo", "pycode", "graph"), spike.views)
        assertTrue(spike.pycode!!.isNotBlank())
        val ev3 = api.convert(File(testData, "hello.ev3").path)
        assertTrue("ev3 views ${ev3.views}", ev3.views.isNotEmpty() && "pycode" in ev3.views)

        // What the viewer posts first: views[0] with its content.
        val first = LegoViewerModel().converted(spike)
        assertEquals("preview", first.view)
        assertTrue(first.content!!.trimStart().startsWith("<"))
        assertEquals(ev3.views.first(), LegoViewerModel().converted(ev3).view)

        // A corrupt file → error view in the viewer.
        val garbage = java.util.Base64.getEncoder().encodeToString("not a zip".toByteArray())
        val bad = runCatching { api.convert(File(testData, "broken.llsp3").path, garbage) }.exceptionOrNull()
        assertTrue("corrupt file: $bad", bad is RpcException)
    }

    @Test
    fun importGraphUsesUnsavedBuffers() = withBridge { api ->
        val main = File(root, "tools/hw-tests/multi/main.py")
        assumeTrue("fixture missing", main.isFile)
        val graph = api.analyzeImports(main.path, emptyList())
        assertTrue(graph.svg.contains("<svg"))
        assertTrue("modules ${graph.modules}", graph.modules.size >= 2)
        val broken = runCatching {
            api.analyzeImports(main.path, listOf(DocumentText(main.path, "import (\n")))
        }.exceptionOrNull() as? RpcException
        assertEquals(RpcErrorCodes.CONVERT_ERROR, broken?.code)
    }

    private fun withBridge(block: suspend (dev.jbport.robothub.bridge.BridgeApi) -> Unit) {
        val script = File(root, "dist/bridge.js")
        val node = BridgeLocator.findNode()
        assumeTrue("node not found", node != null)
        assumeTrue("dist/bridge.js missing (npm run build:bridge)", script.isFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stderr = mutableListOf<String>()
        val proc = BridgeProcess.start(
            node!!, script, listOf("--mock"), scope,
            env = mapOf("BLOCKLYPY_BRIDGE_MOCK" to "1"),
            onRequest = { _, _ -> buildJsonObject { put("text", JsonNull) } },
            onNotification = { _, _ -> },
            onStderr = { synchronized(stderr) { stderr += it } },
        )
        try {
            runBlocking {
                withTimeout(90_000) {
                    proc.api.initialize(listOf(root.path), clientName = "test")
                    block(proc.api)
                    proc.shutdown()
                }
            }
        } catch (e: Throwable) {
            throw AssertionError("bridge stderr:\n${synchronized(stderr) { stderr.takeLast(30).joinToString("\n") }}", e)
        } finally {
            if (proc.process.isAlive) proc.destroy()
            scope.cancel()
        }
    }
}

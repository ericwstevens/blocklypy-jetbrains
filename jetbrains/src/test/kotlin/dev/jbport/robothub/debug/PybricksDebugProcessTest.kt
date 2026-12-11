package dev.jbport.robothub.debug

import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueModifier
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.run.HubLaunchException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** [PybricksDebugProcess] with a fake [DebugBackend] and a recording [XDebugSession]; everything runs unconfined (inline). */
class PybricksDebugProcessTest {
    private val main = Path.of("/proj/main.py")
    private lateinit var scope: CoroutineScope
    private lateinit var backend: FakeBackend
    private lateinit var session: FakeSession
    private lateinit var process: PybricksDebugProcess
    private val positionsAsked = CopyOnWriteArrayList<Pair<Path, Int>>()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        backend = FakeBackend()
        session = FakeSession()
        process = PybricksDebugProcess(
            session.proxy, backend, scope,
            positions = { f, l -> positionsAsked += f to l; null },
            dispatcher = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Suppress("UNCHECKED_CAST")
    private val handler get() = process.breakpointHandlers.single() as XBreakpointHandler<XLineBreakpoint<*>>

    private fun launch() = runBlocking {
        process.sessionInitialized()
        process.launcher.launch(main, null, listOf(DocumentText("/proj/main.py", "x = 1\n")))
    }

    private fun emit(e: DebugEvent) = runBlocking { backend.flow.emit(e) }

    @Test
    fun usesHubLineBreakpointsAndSupportsPause() {
        assertEquals(PybricksLineBreakpointType::class.java, handler.breakpointTypeClass)
        assertTrue(session.called("setPauseActionSupported"))
    }

    @Test
    fun breakpointsSetBeforeLaunchAreSentWithStart() {
        handler.registerBreakpoint(breakpoint(main, 4))
        handler.registerBreakpoint(breakpoint(Path.of("/proj/helper.py"), 1))
        handler.registerBreakpoint(breakpoint(main, 2))
        assertTrue("nothing sent before the program starts", backend.calls.isEmpty())
        launch()
        assertEquals(listOf("start"), backend.calls)
        assertEquals(mapOf(main to listOf(3, 5), Path.of("/proj/helper.py") to listOf(2)), backend.startBreakpoints)
        assertEquals(listOf(SourceDocument(main, "x = 1\n")), backend.startDocuments)
    }

    @Test
    fun eligibleLinesMarkBreakpointsVerifiedOrInvalid() {
        val ok = breakpoint(main, 3) // line 4
        val bad = breakpoint(main, 2) // line 3
        handler.registerBreakpoint(ok)
        handler.registerBreakpoint(bad)
        launch()
        emit(DebugEvent.BreakpointLines(main, setOf(1, 2, 4)))
        assertSame(ok, session.args("setBreakpointVerified").single()[0])
        val invalid = session.args("setBreakpointInvalid").single()
        assertSame(bad, invalid[0])
        assertEquals(PybricksDebugProcess.INVALID_LINE_MESSAGE, invalid[1])
    }

    @Test
    fun breakpointChangesDuringSessionAreSynced() {
        launch()
        backend.setBreakpointsResult = { lines -> lines.map { BreakpointState(it, it == 7) } }
        val bp = breakpoint(main, 6)
        handler.registerBreakpoint(bp)
        assertEquals(listOf(main to listOf(7)), backend.setBreakpointsCalls)
        assertSame(bp, session.args("setBreakpointVerified").single()[0])
        handler.unregisterBreakpoint(bp, false)
        assertEquals(main to emptyList<Int>(), backend.setBreakpointsCalls.last())
    }

    @Test
    fun stopAtBreakpointReportsOneFrameWithVariables() {
        val bp = breakpoint(main, 3)
        handler.registerBreakpoint(bp)
        launch()
        session.breakpointReachedResult = true
        val vars = listOf(
            DebugVariable("i", "3", "int"),
            DebugVariable("xs", "[1, 2]", "list", listOf(DebugVariable("0", "1", "int"), DebugVariable("1", "2", "int"))),
        )
        emit(DebugEvent.Stopped(StopReason.BREAKPOINT, main, 4, vars))
        val args = session.args("breakpointReached").single()
        assertSame(bp, args[0])
        assertNull(args[1])
        val context = args[2] as PybricksSuspendContext
        assertEquals(1, context.executionStacks.size)
        assertSame(context.frame, context.activeExecutionStack.topFrame)
        assertEquals(main to 4, positionsAsked.single())
        assertTrue("suspending breakpoint does not resume", "resume" !in backend.calls)

        val children = children { context.frame.computeChildren(it) }
        assertEquals(listOf("i", "xs"), (0 until children.size()).map { children.getName(it) })
        assertEquals(Presentation("int", "3", false), presentation(children.getValue(0) as PybricksValue))
        val xs = children.getValue(1) as PybricksValue
        assertEquals(Presentation("list", "[1, 2]", true), presentation(xs))
        val nested = children { xs.computeChildren(it) }
        assertEquals(listOf("0", "1"), (0 until nested.size()).map { nested.getName(it) })
        assertTrue("top-level locals can be set", xs.modifier != null)
        assertNull("container items are read-only", (nested.getValue(0) as PybricksValue).modifier)
    }

    @Test
    fun nonSuspendingBreakpointResumesAtOnce() {
        handler.registerBreakpoint(breakpoint(main, 3))
        launch()
        session.breakpointReachedResult = false
        emit(DebugEvent.Stopped(StopReason.BREAKPOINT, main, 4, emptyList()))
        assertEquals(listOf("start", "resume"), backend.calls)
    }

    @Test
    fun stepPauseAndUnknownBreakpointReachPosition() {
        launch()
        emit(DebugEvent.Stopped(StopReason.STEP, main, 2, emptyList()))
        emit(DebugEvent.Stopped(StopReason.BREAKPOINT, main, 9, emptyList())) // no IDE breakpoint there
        assertEquals(2, session.args("positionReached").size)
        assertTrue(session.args("breakpointReached").isEmpty())
    }

    @Test
    fun steppingCommandsMapToBackend() {
        launch()
        process.resume(null)
        process.startStepOver(null)
        process.startStepInto(null)
        process.startStepOut(null)
        process.startForceStepInto(null)
        process.startPausing()
        assertEquals(listOf("start", "resume", "step", "step", "step", "step", "pause"), backend.calls)
    }

    @Test
    fun setValueCallsBackendAndRefreshesSnapshot() {
        launch()
        emit(DebugEvent.Stopped(StopReason.STEP, main, 2, listOf(DebugVariable("speed", "100", "int"))))
        val frame = (session.args("positionReached").single()[0] as PybricksSuspendContext).frame
        val value = children { frame.computeChildren(it) }.getValue(0) as PybricksValue
        val callback = RecordingCallback()
        backend.setVariableResult = { name, v -> DebugVariable(name, v, "int") }
        value.modifier!!.setValue(expression("250"), callback)
        assertEquals(listOf("setVariable speed=250"), backend.calls.drop(1))
        assertEquals(listOf("modified"), callback.events)
        assertEquals(listOf(DebugVariable("speed", "250", "int")), frame.variables)

        backend.setVariableResult = { _, _ -> throw DebugBackendException(DebugBackendException.Kind.OTHER, "SyntaxError") }
        value.modifier!!.setValue(expression("2 +"), callback)
        assertEquals(listOf("modified", "error SyntaxError"), callback.events)
    }

    @Test
    fun runToCursorAddsAOneShotLineUntilTheNextStop() {
        handler.registerBreakpoint(breakpoint(main, 1))
        launch()
        backend.setBreakpointsResult = { lines -> lines.map { BreakpointState(it, true) } }
        process.runTo(main, 8)
        assertEquals(listOf(main to listOf(2, 8)), backend.setBreakpointsCalls)
        assertEquals("resume", backend.calls.last())
        emit(DebugEvent.Stopped(StopReason.BREAKPOINT, main, 8, emptyList()))
        assertEquals(main to listOf(2), backend.setBreakpointsCalls.last())
        assertEquals(1, session.args("positionReached").size)
    }

    @Test
    fun terminatedWithoutHandlerStopsTheSession() {
        launch()
        emit(DebugEvent.Terminated(TerminateReason.FINISHED))
        assertTrue(session.called("stop"))
        // A later breakpoint change is not sent to a finished session.
        handler.registerBreakpoint(breakpoint(main, 1))
        assertTrue(backend.setBreakpointsCalls.isEmpty())
    }

    @Test
    fun unsupportedHubFailsWithClearMessage() {
        backend.startError = DebugBackendException(DebugBackendException.Kind.NOT_SUPPORTED, "not a Pybricks hub")
        try {
            launch()
            fail("expected HubLaunchException")
        } catch (e: HubLaunchException) {
            assertTrue(e.message!!, e.message!!.contains("Pybricks firmware"))
            assertEquals(e.message, session.args("reportError").single()[0])
        }
    }

    @Test
    fun stopIgnoresNoSessionButSendsStop() {
        launch()
        backend.stopError = DebugBackendException(DebugBackendException.Kind.NO_SESSION, "no session")
        runBlocking { process.launcher.stop() }
        assertEquals("stop", backend.calls.last())
    }

    // --- fakes ---

    private data class Presentation(val type: String?, val value: String, val hasChildren: Boolean)

    private fun presentation(v: PybricksValue): Presentation {
        var result: Presentation? = null
        val node = proxy<XValueNode> { m, args ->
            if (m == "setPresentation" && args.size == 4) result = Presentation(args[1] as String?, args[2] as String, args[3] as Boolean)
            null
        }
        v.computePresentation(node, XValuePlace.TREE)
        return result!!
    }

    private fun children(compute: (XCompositeNode) -> Unit): XValueChildrenList {
        var result: XValueChildrenList? = null
        compute(proxy<XCompositeNode> { m, args ->
            if (m == "addChildren") result = args[0] as XValueChildrenList
            null
        })
        return result!!
    }

    private fun expression(text: String) = proxy<com.intellij.xdebugger.XExpression> { m, _ -> if (m == "getExpression") text else null }

    private fun breakpoint(file: Path, line0: Int): XLineBreakpoint<*> {
        lateinit var self: XLineBreakpoint<*>
        self = proxy { m, args ->
            when (m) {
                "getFileUrl" -> "file://$file"
                "getLine" -> line0
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                "toString" -> "bp $file:$line0"
                else -> null
            }
        }
        return self
    }

    private class RecordingCallback : XValueModifier.XModificationCallback {
        val events = CopyOnWriteArrayList<String>()
        override fun valueModified() {
            events += "modified"
        }

        override fun errorOccurred(errorMessage: String) {
            events += "error $errorMessage"
        }
    }

    private class FakeSession {
        val calls = CopyOnWriteArrayList<Pair<String, List<Any?>>>()
        @Volatile var breakpointReachedResult = true
        val proxy: XDebugSession = proxy { m, args ->
            calls += m to args
            when (m) {
                "breakpointReached" -> breakpointReachedResult
                "toString" -> "FakeSession"
                else -> null
            }
        }

        fun called(name: String) = calls.any { it.first == name }
        fun args(name: String) = calls.filter { it.first == name }.map { it.second }
    }

    private class FakeBackend : DebugBackend {
        val flow = MutableSharedFlow<DebugEvent>(extraBufferCapacity = 64)
        override val events = flow
        val calls = CopyOnWriteArrayList<String>()
        var startBreakpoints: Map<Path, List<Int>>? = null
        var startDocuments: List<SourceDocument>? = null
        var startError: DebugBackendException? = null
        var stopError: DebugBackendException? = null
        val setBreakpointsCalls = CopyOnWriteArrayList<Pair<Path, List<Int>>>()
        var setBreakpointsResult: (List<Int>) -> List<BreakpointState> = { lines -> lines.map { BreakpointState(it, false) } }
        var setVariableResult: (String, String) -> DebugVariable = { n, v -> DebugVariable(n, v, "") }

        override suspend fun start(file: Path, documents: List<SourceDocument>, breakpoints: Map<Path, List<Int>>, stopOnEntry: Boolean) {
            calls += "start"
            startError?.let { throw it }
            startBreakpoints = breakpoints
            startDocuments = documents
        }

        override suspend fun setBreakpoints(file: Path, lines: List<Int>): List<BreakpointState> {
            setBreakpointsCalls += file to lines
            return setBreakpointsResult(lines)
        }

        override suspend fun resume() {
            calls += "resume"
        }

        override suspend fun step() {
            calls += "step"
        }

        override suspend fun pause() {
            calls += "pause"
        }

        override suspend fun setVariable(name: String, value: String): DebugVariable {
            calls += "setVariable $name=$value"
            return setVariableResult(name, value)
        }

        override suspend fun stop() {
            calls += "stop"
            stopError?.let { throw it }
        }
    }

    private companion object {
        /** A recording proxy for interface [T]; unhandled calls return null / false / 0. */
        inline fun <reified T : Any> proxy(crossinline handler: (String, List<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                val result = handler(method.name, args?.toList() ?: emptyList())
                result ?: when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            } as T
    }
}

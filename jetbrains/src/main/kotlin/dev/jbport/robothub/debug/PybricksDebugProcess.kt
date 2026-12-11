package dev.jbport.robothub.debug

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueModifier
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.run.HubLaunchException
import dev.jbport.robothub.run.HubProgramLauncher
import dev.jbport.robothub.run.HubProgramProcessHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Maps hub file:line (1-based) to an editor position. */
fun interface SourcePositions {
    fun create(file: Path, line: Int): XSourcePosition?

    companion object {
        /** Call off the EDT (may refresh the VFS). */
        val LOCAL = SourcePositions { file, line ->
            val fs = LocalFileSystem.getInstance()
            val vf = fs.findFileByNioFile(file) ?: fs.refreshAndFindFileByNioFile(file)
            vf?.let { runReadActionBlocking { XDebuggerUtil.getInstance().createPosition(it, (line - 1).coerceAtLeast(0)) } }
        }
    }
}

/**
 * XDebugger front end of a hub debug session over a [DebugBackend]. [PybricksLineBreakpointType] breakpoints are
 * sent per file; those on lines the hub cannot stop on are marked invalid once the file is compiled.
 * Every stop is one frame with a snapshot of locals; Step Over/Into/Out all mean "stop at the next eligible line".
 *
 * The program itself runs through [HubProgramProcessHandler] (console, output, stdin, end of run) with [launcher];
 * stopping the session stops the handler, which sends `stop` to the backend.
 */
class PybricksDebugProcess(
    session: XDebugSession,
    private val backend: DebugBackend,
    /** Cancelled in [stop]; event handling and commands run here. */
    private val scope: CoroutineScope,
    private val positions: SourcePositions = SourcePositions.LOCAL,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val stopOnEntry: Boolean = false,
) : XDebugProcess(session) {
    private val registry = BreakpointRegistry<XLineBreakpoint<*>>()
    private val initialized = CompletableDeferred<Unit>()
    private val syncMutex = Mutex()
    @Volatile private var launched = false
    @Volatile private var terminated = false
    @Volatile private var handler: HubProgramProcessHandler? = null
    @Volatile private var console: ExecutionConsole? = null
    private val breakpointHandler = LineBreakpointHandler()

    /** Starts/stops the program for the process handler (`debug.start` / `debug.stop`). */
    val launcher: HubProgramLauncher = object : HubProgramLauncher {
        override val verb = "Debugging"

        override suspend fun launch(file: Path, slot: Int?, documents: List<DocumentText>): Int? {
            // Breakpoints are registered while the session initializes; send them with `start`.
            if (withTimeoutOrNull(INIT_TIMEOUT_MS) { initialized.await() } == null) {
                thisLogger().info("LEGO Hub debug: session not initialized after $INIT_TIMEOUT_MS ms, starting anyway")
            }
            launched = true
            val docs = documents.mapNotNull { d -> path(d.path)?.let { SourceDocument(it, d.text) } }
            try {
                backend.start(file, docs, registry.snapshot(), stopOnEntry)
            } catch (e: DebugBackendException) {
                val message = describe(e)
                session.reportError(message)
                throw HubLaunchException(message, e)
            }
            return null
        }

        override suspend fun stop() {
            if (terminated) return
            try {
                backend.stop()
            } catch (e: DebugBackendException) {
                // NoDebugSession: the program ended meanwhile.
                if (e.kind != DebugBackendException.Kind.NO_SESSION) throw e
            }
        }
    }

    init {
        session.setPauseActionSupported(true)
        scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) { backend.events.collect { onEvent(it) } }
    }

    /** Called by the runner before the session uses [getProcessHandler] / [createConsole]. */
    fun attach(handler: HubProgramProcessHandler, console: ExecutionConsole) {
        this.handler = handler
        this.console = console
    }

    override fun doGetProcessHandler(): ProcessHandler? = handler ?: super.doGetProcessHandler()

    override fun createConsole(): ExecutionConsole = console ?: super.createConsole()

    override fun getEditorsProvider(): XDebuggerEditorsProvider = PybricksEditorsProvider

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = arrayOf(breakpointHandler)

    override fun sessionInitialized() {
        initialized.complete(Unit)
    }

    override fun resume(context: XSuspendContext?) = command { backend.resume() }

    override fun startStepOver(context: XSuspendContext?) = command { backend.step() }

    override fun startStepInto(context: XSuspendContext?) = command { backend.step() }

    override fun startForceStepInto(context: XSuspendContext?) = command { backend.step() }

    override fun startStepOut(context: XSuspendContext?) = command { backend.step() }

    override fun startPausing() = command { backend.pause() }

    /** A one-shot breakpoint at [position], then continue. */
    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        runTo(position.file.takeIf { it.isInLocalFileSystem }?.let { path(it.path) }, position.line + 1)
    }

    internal fun runTo(file: Path?, line: Int) {
        if (file != null && registry.verdict(file, line) == false) {
            session.reportMessage("The hub cannot stop on line $line; running to the next breakpoint.", MessageType.WARNING)
        }
        command {
            if (file != null) registry.setRunTo(file, line).forEach { sync(it) }
            backend.resume()
        }
    }

    /** The session ended (the handler sends `stop` to the hub when the user stops it). */
    override fun stop() {
        scope.cancel()
    }

    internal suspend fun onEvent(e: DebugEvent) {
        when (e) {
            is DebugEvent.BreakpointLines -> applyVerdicts(registry.setEligible(e.file, e.lines))
            is DebugEvent.Breakpoints -> applyVerdicts(registry.applyStates(e.file, e.breakpoints))
            is DebugEvent.Stopped -> onStopped(e)
            is DebugEvent.Terminated -> onTerminated(e.reason)
        }
    }

    private suspend fun onStopped(e: DebugEvent.Stopped) {
        // Any stop ends a "run to cursor".
        registry.runTo()?.let { registry.setRunTo(null, 0).forEach { f -> sync(f) } }
        val frame = PybricksStackFrame(e.file, e.line, positions.create(e.file, e.line), e.variables, ::setVariable)
        val context = PybricksSuspendContext(frame)
        val breakpoint = if (e.reason == StopReason.BREAKPOINT) registry.find(e.file, e.line) else null
        if (breakpoint != null) {
            // False: a non-suspending (logging) breakpoint, or its condition does not hold.
            if (!session.breakpointReached(breakpoint, null, context)) command { backend.resume() }
            return
        }
        session.positionReached(context)
        if (e.reason == StopReason.EXCEPTION) {
            session.reportMessage("Stopped on an exception" + (e.message?.let { ": $it" } ?: ""), MessageType.WARNING)
        }
    }

    private fun onTerminated(reason: TerminateReason) {
        if (terminated) return
        terminated = true
        val h = handler
        if (h == null) {
            session.stop()
            return
        }
        val (code, message) = when (reason) {
            TerminateReason.FINISHED, TerminateReason.OTHER -> 0 to "Program finished."
            TerminateReason.STOPPED -> 0 to "Program stopped."
            TerminateReason.ERROR -> 1 to "Program ended with an error."
            TerminateReason.DISCONNECTED -> 1 to "Hub disconnected; debug session ended."
        }
        if (reason == TerminateReason.DISCONNECTED) {
            h.programEnded(code, message)
        } else {
            // `programState` (with the error message) normally ends the run just before or after; give it a moment.
            scope.launch(dispatcher) {
                delay(END_GRACE_MS)
                h.programEnded(code, message)
            }
        }
    }

    private fun setVariable(frame: PybricksStackFrame, name: String, value: String, callback: XValueModifier.XModificationCallback) {
        scope.launch(dispatcher) {
            try {
                frame.update(backend.setVariable(name, value))
                callback.valueModified()
            } catch (e: DebugBackendException) {
                callback.errorOccurred(
                    if (e.kind == DebugBackendException.Kind.NO_SESSION) "The program is not stopped." else e.message ?: "Could not set $name",
                )
            }
        }
    }

    private fun applyVerdicts(verdicts: List<Pair<XLineBreakpoint<*>, Boolean>>) {
        for ((bp, ok) in verdicts) {
            if (ok) session.setBreakpointVerified(bp) else session.setBreakpointInvalid(bp, INVALID_LINE_MESSAGE)
        }
    }

    /** Sends the current lines of [file]; applies the verification the backend answers. */
    private suspend fun sync(file: Path) {
        if (!launched || terminated) return
        try {
            syncMutex.withLock {
                val states = backend.setBreakpoints(file, registry.lines(file))
                applyVerdicts(registry.applyStates(file, states))
            }
        } catch (e: DebugBackendException) {
            thisLogger().info("LEGO Hub debug: setBreakpoints($file) failed: ${e.message}")
        }
    }

    private fun command(block: suspend () -> Unit) {
        scope.launch(dispatcher) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DebugBackendException) {
                thisLogger().info("LEGO Hub debug: command failed: ${e.kind} ${e.message}")
                if (e.kind != DebugBackendException.Kind.NO_SESSION && !terminated) session.reportError(describe(e))
            }
        }
    }

    private inner class LineBreakpointHandler :
        XBreakpointHandler<XLineBreakpoint<XBreakpointProperties<*>>>(PybricksLineBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>) {
            val file = breakpointFile(breakpoint) ?: return
            registry.add(breakpoint, file, breakpoint.line + 1)?.let { applyVerdicts(listOf(breakpoint to it)) }
            if (launched) scope.launch(dispatcher) { sync(file) }
        }

        override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) {
            val file = registry.remove(breakpoint) ?: return
            if (launched) scope.launch(dispatcher) { sync(file) }
        }
    }

    companion object {
        const val INVALID_LINE_MESSAGE = "The hub cannot stop on this line. Put the breakpoint on a line with a statement."
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val END_GRACE_MS = 1_000L

        fun breakpointFile(bp: XLineBreakpoint<*>): Path? {
            val url = bp.fileUrl ?: return null
            if (!url.startsWith("file://")) return null
            return path(VfsUtilCore.urlToPath(url))
        }

        fun path(s: String): Path? = try {
            Path.of(s).normalize()
        } catch (_: InvalidPathException) {
            null
        }

        fun describe(e: DebugBackendException): String = when (e.kind) {
            DebugBackendException.Kind.NOT_CONNECTED ->
                "No hub connected. Connect a Pybricks hub in the LEGO Hub tool window, then debug again."
            DebugBackendException.Kind.NOT_SUPPORTED ->
                "This hub cannot debug programs: debugging needs Pybricks firmware (${e.message}). Use Run instead."
            DebugBackendException.Kind.BUSY ->
                "The hub is busy: a program, the REPL or another debug session is running. Stop or close it first."
            DebugBackendException.Kind.COMPILE_ERROR -> "Compile error: ${e.message}"
            DebugBackendException.Kind.RUN_ERROR -> "Could not start the program: ${e.message}"
            DebugBackendException.Kind.FILE_NOT_FOUND -> "File not found: ${e.message}"
            DebugBackendException.Kind.NO_SESSION -> "No debug session on the hub (${e.message})."
            DebugBackendException.Kind.UNAVAILABLE -> "Bridge not available: ${e.message}. See the LEGO Hub tool window."
            DebugBackendException.Kind.OTHER -> e.message ?: "Debugger error"
        }
    }
}

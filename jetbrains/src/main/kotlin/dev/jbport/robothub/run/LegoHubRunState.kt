package dev.jbport.robothub.run

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.hub.HubLabels
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.hub.NoHubException
import dev.jbport.robothub.repl.EchoFilter
import dev.jbport.robothub.repl.LineBufferingOutputStream
import dev.jbport.robothub.repl.OutputRouter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class LegoHubRunState(private val env: ExecutionEnvironment, private val config: LegoHubRunConfiguration) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val file = programFile()
        val console = createConsole(file)
        val handler = createHandler(file, CompileAndRunLauncher)
        console.attachToProcess(handler)
        return DefaultExecutionResult(console, handler)
    }

    /** The program file; throws when it does not exist. */
    fun programFile(): Path = config.resolvedFile()?.takeIf { Files.isRegularFile(it) }
        ?: throw ExecutionException("Python file not found: ${config.scriptPath.ifBlank { "(none)" }}")

    /** The run console with hub traceback links (shared by Run and Debug). */
    fun createConsole(file: Path): ConsoleView {
        val project = env.project
        val builder = TextConsoleBuilderFactory.getInstance().createBuilder(project)
        builder.addFilter(HubTracebackFilter(project, file))
        builder.addFilter(OpenHubToolWindowFilter(project))
        return builder.console
    }

    fun createHandler(file: Path, launcher: HubProgramLauncher): HubProgramProcessHandler =
        HubProgramProcessHandler(env.project, file, config.slotNumber(), config.autoConnect, launcher)
}

/**
 * How [HubProgramProcessHandler] starts and stops its program: `compileAndRun` ([CompileAndRunLauncher]) or a
 * debug session. Everything else (connecting, unsaved buffers, output, stdin, end of run) is shared.
 */
interface HubProgramLauncher {
    /** "Running" / "Debugging", for console messages. */
    val verb: String

    /**
     * Compiles and starts [file]; returns once the program runs, with the HubOS slot used (or null).
     * Throw [HubLaunchException] with a user-facing message, or [RpcException] (described by the handler).
     */
    suspend fun launch(file: Path, slot: Int?, documents: List<DocumentText>): Int?

    /** Stops the running program; the handler then waits for `programState: finished`. */
    suspend fun stop()
}

/** A failed launch with a message for the console as is. */
class HubLaunchException(message: String, cause: Throwable? = null) : Exception(message, cause)

object CompileAndRunLauncher : HubProgramLauncher {
    override val verb = "Running"

    override suspend fun launch(file: Path, slot: Int?, documents: List<DocumentText>): Int? =
        BridgeService.getInstance().api().compileAndRun(file.toString(), slot, documents).slot

    override suspend fun stop() = BridgeService.getInstance().api().stop()
}

/**
 * The "process" of a LEGO Hub run: no OS process, just one bridge `compileAndRun` and the program's
 * notifications. Starts when the console attaches; ■ sends `stop` and terminates on `finished`.
 */
class HubProgramProcessHandler(
    private val project: Project,
    val file: Path,
    private val slot: Int?,
    private val autoConnect: Boolean,
    private val launcher: HubProgramLauncher = CompileAndRunLauncher,
) : ProcessHandler() {
    enum class Phase { CONNECTING, COMPILING, RUNNING, DONE }

    private val service = LegoHubRunService.getInstance(project)
    private val terminated = AtomicBoolean()
    private val exit = CompletableDeferred<Int>()
    private val stopRequested = AtomicBoolean()
    @Volatile private var job: Job? = null
    @Volatile var phase = Phase.CONNECTING
        private set
    /** `finished` counts only once this run's program started (an older program may finish first). */
    @Volatile private var started = false
    /** Output of a REPL session (another tab) is not this run's. Only touched by the event collector. */
    private val router = OutputRouter(HubSessionService.getInstance().state.value.replOpen)
    private val echo = EchoFilter()
    /** Console input lines, sent in order by [run] once the program has started. */
    private val inputs = Channel<String>(Channel.UNLIMITED)
    private val processInput = LineBufferingOutputStream { inputs.trySend(it) }

    init {
        addProcessListener(object : ProcessListener {
            override fun startNotified(event: ProcessEvent) {
                job = service.launchRun(this@HubProgramProcessHandler) { run() }
            }
        })
    }

    private suspend fun run() {
        val bridge = BridgeService.getInstance()
        var code = 1
        try {
            system("${launcher.verb} ${file.fileName} on the hub…\n")
            val device = HubSessionService.getInstance().ensureConnected(autoConnect) { system("$it\n") }
            system("Hub: ${HubLabels.name(device)} (${HubLabels.type(device)})\n")
            bridge.api()
            val documents = unsavedDocuments()
            val headerSlot = slot ?: readAction { headerSlot() }
            if (stopRequested.get()) {
                code = 0
                return
            }
            phase = Phase.COMPILING
            code = coroutineScope {
                val events = launch(start = CoroutineStart.UNDISPATCHED) { bridge.events.collect { onEvent(it) } }
                try {
                    val usedSlot = launcher.launch(file, headerSlot, documents)
                    started = true
                    phase = Phase.RUNNING
                    if (device.os.equals("hubos", ignoreCase = true)) usedSlot?.let { system("Started in slot $it.\n") }
                    if (stopRequested.get()) service.cs.launch(Dispatchers.IO) { stopAndWait() }
                    val writer = launch { for (text in inputs) sendInput(text) }
                    try {
                        exit.await()
                    } finally {
                        writer.cancel()
                    }
                } finally {
                    events.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (!stopRequested.get()) throw e
            code = 0
        } catch (e: NoHubException) {
            error("${e.message} Connect a hub in the LEGO Hub tool window, then run again.\n")
            service.notifyNoHub(e.message ?: "No hub connected.")
        } catch (e: RpcException) {
            error(describe(e) + "\n")
        } catch (e: HubLaunchException) {
            error(e.message + "\n")
        } catch (e: Exception) {
            thisLogger().warn("LEGO Hub run failed", e)
            error("Run failed: ${e.message}\n")
        } finally {
            terminate(code)
        }
    }

    private fun describe(e: RpcException): String = when (e.code) {
        RpcErrorCodes.BUSY -> "The hub is busy: another program or the REPL is running, or an upload is in progress. Stop or close it first."
        RpcErrorCodes.NOT_CONNECTED -> "No hub connected. Open the LEGO Hub tool window to connect."
        RpcErrorCodes.COMPILE_ERROR -> "Compile error: ${e.message}"
        RpcErrorCodes.RUN_ERROR -> "Could not start the program: ${e.message}"
        RpcErrorCodes.FILE_NOT_FOUND -> "File not found: ${e.message}"
        RpcErrorCodes.CANCELLED -> "Bridge not available: ${e.message}. See the LEGO Hub tool window."
        else -> e.message ?: e.toString()
    }

    /** Program `stdin`: the hub echoes what `input()` reads, and the console already shows it. */
    private suspend fun sendInput(text: String) {
        if (text.endsWith("\n")) echo.expect(text.removeSuffix("\n").removeSuffix("\r"))
        try {
            BridgeService.getInstance().api().stdinWrite(text)
        } catch (e: RpcException) {
            echo.reset()
            error(
                when (e.code) {
                    RpcErrorCodes.NOT_RUNNING -> "Input not sent: the program is not running.\n"
                    RpcErrorCodes.NOT_SUPPORTED -> "Input not sent: this hub does not accept program input.\n"
                    else -> "Input not sent: ${e.message}\n"
                },
            )
        }
    }

    private fun onEvent(e: BridgeEvent) {
        val target = router.route(e)
        when (e) {
            is BridgeEvent.Stdout -> if (target == OutputRouter.Target.PROGRAM) {
                echo.filter(e.text).takeIf { it.isNotEmpty() }?.let { notifyTextAvailable(it, ProcessOutputTypes.STDOUT) }
            }
            is BridgeEvent.Stderr -> if (target == OutputRouter.Target.PROGRAM) notifyTextAvailable(e.text, ProcessOutputTypes.STDERR)
            // A REPL session never ends (or starts) a run.
            is BridgeEvent.ProgramState -> if (!e.isRepl) when (e.state) {
                "compiling" -> system("Compiling…\n")
                "uploading" -> system("Uploading…\n")
                "running" -> {
                    started = true
                    phase = Phase.RUNNING
                    system("Program running.\n")
                }
                "finished" -> if (started) {
                    system(if (stopRequested.get()) "Program stopped.\n" else "Program finished.\n")
                    exit.complete(0)
                }
                // A traceback (already on stdout) or a failed compile/upload (the compileAndRun error follows).
                "error" -> if (started) {
                    system("Program ended with an error${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}.\n")
                    exit.complete(1)
                }
            }
            is BridgeEvent.Diagnostic -> {
                val d = e.diagnostic
                if (d == null) service.clearDiagnostic() else service.showDiagnostic(d, file)
            }
            is BridgeEvent.ConnectionState -> if (e.state == "disconnected" && started) {
                error("Hub disconnected.\n")
                exit.complete(1)
            }
            else -> {}
        }
    }

    private fun headerSlot(): Int? {
        val vf = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return null
        val text = FileDocumentManager.getInstance().getDocument(vf)?.charsSequence ?: return null
        return MagicHeader.find(text)?.slot
    }

    /** Every unsaved `.py` buffer of the project (shadows disk content for the program and its imports). */
    private suspend fun unsavedDocuments(): List<DocumentText> = readAction { UnsavedDocuments.python(project, file) }

    /** `stop`, then give the hub [STOP_TIMEOUT_MS] to report `finished` before detaching anyway. */
    private suspend fun stopAndWait() {
        sendStop()
        delay(STOP_TIMEOUT_MS)
        if (exit.complete(0)) system("The hub did not report the program as stopped; detached.\n")
    }

    private suspend fun sendStop() {
        try {
            launcher.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().info("LEGO Hub: stop failed: $e")
            exit.complete(0)
        }
    }

    /** The program ended in a way only the launcher knows about (e.g. the debug session terminated). */
    fun programEnded(code: Int, message: String?) {
        if (exit.isCompleted) return
        message?.let { if (code == 0) system("$it\n") else error("$it\n") }
        exit.complete(code)
    }

    override fun destroyProcessImpl() {
        if (!stopRequested.compareAndSet(false, true)) return
        system("Stopping…\n")
        when (phase) {
            Phase.CONNECTING -> job?.cancel()
            Phase.COMPILING -> {} // run() stops the program as soon as compileAndRun returns
            Phase.RUNNING -> service.cs.launch(Dispatchers.IO) { stopAndWait() }
            Phase.DONE -> {}
        }
    }

    override fun detachProcessImpl() {
        job?.cancel()
        inputs.close()
        processInput.close()
        if (terminated.compareAndSet(false, true)) {
            phase = Phase.DONE
            notifyProcessDetached()
        }
    }

    private fun terminate(code: Int) {
        inputs.close()
        processInput.close()
        if (terminated.compareAndSet(false, true)) {
            phase = Phase.DONE
            service.runEnded(this)
            notifyProcessTerminated(code)
        }
    }

    private fun system(text: String) = notifyTextAvailable(text, ProcessOutputTypes.SYSTEM)
    private fun error(text: String) = notifyTextAvailable(text, ProcessOutputTypes.STDERR)

    override fun detachIsDefault(): Boolean = false
    /** Typed console input; each line goes to the program via `stdin.write`. */
    override fun getProcessInput(): OutputStream = processInput

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}

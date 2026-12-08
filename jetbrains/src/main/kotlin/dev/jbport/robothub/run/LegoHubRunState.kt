package dev.jbport.robothub.run

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.hub.HubLabels
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.hub.NoHubException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class LegoHubRunState(private val env: ExecutionEnvironment, private val config: LegoHubRunConfiguration) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val project = env.project
        val file = config.resolvedFile()?.takeIf { Files.isRegularFile(it) }
            ?: throw ExecutionException("Python file not found: ${config.scriptPath.ifBlank { "(none)" }}")
        val slot = config.slotNumber()
        val builder = TextConsoleBuilderFactory.getInstance().createBuilder(project)
        builder.addFilter(HubTracebackFilter(project, file))
        builder.addFilter(OpenHubToolWindowFilter(project))
        val console = builder.console
        val handler = HubProgramProcessHandler(project, file, slot, config.autoConnect)
        console.attachToProcess(handler)
        return DefaultExecutionResult(console, handler)
    }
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
            system("Running ${file.fileName} on the hub…\n")
            val device = HubSessionService.getInstance().ensureConnected(autoConnect) { system("$it\n") }
            system("Hub: ${HubLabels.name(device)} (${HubLabels.type(device)})\n")
            val api = bridge.api()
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
                    val r = api.compileAndRun(file.toString(), headerSlot, documents)
                    started = true
                    phase = Phase.RUNNING
                    if (device.os.equals("hubos", ignoreCase = true)) r.slot?.let { system("Started in slot $it.\n") }
                    if (stopRequested.get()) service.cs.launch(Dispatchers.IO) { stopAndWait() }
                    exit.await()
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
        } catch (e: Exception) {
            thisLogger().warn("LEGO Hub run failed", e)
            error("Run failed: ${e.message}\n")
        } finally {
            terminate(code)
        }
    }

    private fun describe(e: RpcException): String = when (e.code) {
        RpcErrorCodes.BUSY -> "The hub is busy: another program is being compiled or uploaded. Wait for it or stop it first."
        RpcErrorCodes.NOT_CONNECTED -> "No hub connected. Open the LEGO Hub tool window to connect."
        RpcErrorCodes.COMPILE_ERROR -> "Compile error: ${e.message}"
        RpcErrorCodes.RUN_ERROR -> "Could not start the program: ${e.message}"
        RpcErrorCodes.FILE_NOT_FOUND -> "File not found: ${e.message}"
        RpcErrorCodes.CANCELLED -> "Bridge not available: ${e.message}. See the LEGO Hub tool window."
        else -> e.message ?: e.toString()
    }

    private fun onEvent(e: BridgeEvent) {
        when (e) {
            is BridgeEvent.Stdout -> notifyTextAvailable(e.text, ProcessOutputTypes.STDOUT)
            is BridgeEvent.Stderr -> notifyTextAvailable(e.text, ProcessOutputTypes.STDERR)
            is BridgeEvent.ProgramState -> when (e.state) {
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
    private suspend fun unsavedDocuments(): List<DocumentText> = readAction {
        val fdm = FileDocumentManager.getInstance()
        val index = ProjectFileIndex.getInstance(project)
        fdm.unsavedDocuments.mapNotNull { doc ->
            val vf = fdm.getFile(doc) ?: return@mapNotNull null
            if (!vf.isInLocalFileSystem || !vf.name.endsWith(".py", ignoreCase = true)) return@mapNotNull null
            val path = vf.toNioPath()
            if (!index.isInContent(vf) && path != file) return@mapNotNull null
            DocumentText(path.toString(), doc.text)
        }
    }

    /** `stop`, then give the hub [STOP_TIMEOUT_MS] to report `finished` before detaching anyway. */
    private suspend fun stopAndWait() {
        sendStop()
        delay(STOP_TIMEOUT_MS)
        if (exit.complete(0)) system("The hub did not report the program as stopped; detached.\n")
    }

    private suspend fun sendStop() {
        try {
            BridgeService.getInstance().api().stop()
        } catch (e: RpcException) {
            thisLogger().info("LEGO Hub: stop failed: $e")
            exit.complete(0)
        }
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
        if (terminated.compareAndSet(false, true)) {
            phase = Phase.DONE
            notifyProcessDetached()
        }
    }

    private fun terminate(code: Int) {
        if (terminated.compareAndSet(false, true)) {
            phase = Phase.DONE
            service.runEnded(this)
            notifyProcessTerminated(code)
        }
    }

    private fun system(text: String) = notifyTextAvailable(text, ProcessOutputTypes.SYSTEM)
    private fun error(text: String) = notifyTextAvailable(text, ProcessOutputTypes.STDERR)

    override fun detachIsDefault(): Boolean = false
    override fun getProcessInput(): OutputStream? = null

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}

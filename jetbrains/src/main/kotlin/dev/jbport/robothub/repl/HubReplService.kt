package dev.jbport.robothub.repl

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.HubSessionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The hub REPL for one project's "REPL" tab: `repl.open` / `repl.write` / `repl.close` and the REPL's share
 * of the hub output. Writes are sent in order from one coroutine; nothing here blocks the caller.
 */
@Service(Service.Level.PROJECT)
class HubReplService(private val cs: CoroutineScope) {
    enum class Status { CLOSED, OPENING, OPEN, CLOSING }

    data class State(val connected: Boolean = false, val status: Status = Status.CLOSED) {
        val canType get() = connected && status == Status.OPEN
    }

    enum class Kind { OUTPUT, ERROR, INPUT, SYSTEM }

    /** The REPL console. [print] is called from background threads. */
    interface Sink {
        fun print(text: String, kind: Kind)
        fun clear()
    }

    private val bridge = BridgeService.getInstance()
    private val session = HubSessionService.getInstance()
    private val lock = Any()
    private val router = OutputRouter(session.state.value.replOpen)
    private val echo = EchoFilter()
    private val writes = Channel<String>(Channel.UNLIMITED)
    @Volatile private var sink: Sink? = null

    private val _state = MutableStateFlow(
        State(session.state.value.connection == ConnectionPhase.CONNECTED, if (session.state.value.replOpen) Status.OPEN else Status.CLOSED),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        cs.launch(start = CoroutineStart.UNDISPATCHED) { bridge.events.collect { onEvent(it) } }
        cs.launch {
            session.state.collect { s ->
                val connected = s.connection == ConnectionPhase.CONNECTED
                _state.update { it.copy(connected = connected) }
                if (!connected) toClosed(null)
            }
        }
        cs.launch(Dispatchers.IO) { for (text in writes) write(text) }
    }

    /** Connects the tab's console until [parent] is disposed. */
    fun attach(parent: Disposable, sink: Sink) {
        this.sink = sink
        Disposer.register(parent) { if (this.sink === sink) this.sink = null }
    }

    /** Calls [onEdt] on the EDT with every state until [parent] is disposed. */
    fun observe(parent: Disposable, onEdt: (State) -> Unit) {
        val job = cs.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { state.collect { onEdt(it) } }
        Disposer.register(parent) { job.cancel() }
    }

    fun open() {
        if (!transition(Status.CLOSED, Status.OPENING)) return
        echo.reset()
        system("Opening the REPL…\n")
        cs.launch(Dispatchers.IO) {
            try {
                bridge.api().replOpen()
                transition(Status.OPENING, Status.OPEN)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                thisLogger().info("Robot Hub: repl.open failed: $e")
                transition(Status.OPENING, Status.CLOSED)
                system(describe(e) + "\n")
            }
        }
    }

    fun close() {
        val from = state.value.status
        if (from != Status.OPEN && from != Status.OPENING) return
        if (!transition(from, Status.CLOSING)) return
        cs.launch(Dispatchers.IO) {
            try {
                bridge.api().replClose()
                toClosed("REPL closed.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                if (e.code == RpcErrorCodes.NOT_RUNNING) {
                    toClosed("REPL closed.")
                } else {
                    transition(Status.CLOSING, Status.OPEN)
                    system(describe(e) + "\n")
                }
            }
        }
    }

    /** Sends one typed line; shows it in the console as user input. */
    fun send(line: String) {
        if (!state.value.canType) {
            system("The REPL is not open.\n")
            return
        }
        sink?.print(line + "\n", Kind.INPUT)
        echo.expect(line)
        writes.trySend(line + "\n")
    }

    /** Ctrl-C: KeyboardInterrupt on the hub. */
    fun interrupt() = control(CTRL_C)

    /** Ctrl-D: soft reboot / end of paste mode, as on a serial REPL. */
    fun endOfInput() = control(CTRL_D)

    fun clear() {
        sink?.clear()
    }

    private fun control(text: String) {
        if (!state.value.canType) return
        echo.reset()
        writes.trySend(text)
    }

    private suspend fun write(text: String) {
        try {
            bridge.api().replWrite(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            thisLogger().info("Robot Hub: repl.write failed: $e")
            if (e.code == RpcErrorCodes.NOT_RUNNING || e.code == RpcErrorCodes.NOT_CONNECTED) toClosed(describe(e))
            else system(describe(e) + "\n")
        }
    }

    private fun onEvent(e: BridgeEvent) {
        val target = synchronized(lock) { router.route(e) }
        when (e) {
            is BridgeEvent.ProgramState -> if (e.isRepl) {
                when (e.state) {
                    "running" -> _state.update { if (it.status == Status.OPENING || it.status == Status.CLOSED) it.copy(status = Status.OPEN) else it }
                    "finished" -> toClosed("REPL closed.")
                    "error" -> toClosed("REPL ended${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}.")
                }
            } else if (e.state == "running") {
                toClosed(null)
            }
            is BridgeEvent.Stdout -> if (target == OutputRouter.Target.REPL) print(echo.filter(e.text), Kind.OUTPUT)
            is BridgeEvent.Stderr -> if (target == OutputRouter.Target.REPL) print(e.text, Kind.ERROR)
            is BridgeEvent.ConnectionState -> if (e.state != "connected") toClosed("Hub disconnected.")
            else -> {}
        }
    }

    /** Moves to CLOSED from any other status; prints [message] only if the status changed. */
    private fun toClosed(message: String?) {
        var changed = false
        _state.update {
            changed = it.status != Status.CLOSED
            it.copy(status = Status.CLOSED)
        }
        if (changed) {
            echo.reset()
            message?.let { system("$it\n") }
        }
    }

    private fun transition(from: Status, to: Status): Boolean {
        var ok = false
        _state.update {
            ok = it.status == from
            if (ok) it.copy(status = to) else it
        }
        return ok
    }

    private fun print(text: String, kind: Kind) {
        if (text.isNotEmpty()) sink?.print(text, kind)
    }

    private fun system(text: String) = print(text, Kind.SYSTEM)

    companion object {
        const val CTRL_C = "\u0003"
        const val CTRL_D = "\u0004"

        fun getInstance(project: Project): HubReplService = project.service()

        fun describe(e: RpcException): String = when (e.code) {
            RpcErrorCodes.BUSY -> "The hub is busy: a program or REPL is already running. Stop it first."
            RpcErrorCodes.NOT_SUPPORTED -> "This hub does not support a REPL${e.message?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}."
            RpcErrorCodes.NOT_CONNECTED -> "No hub connected. Connect one in the Hub tab."
            RpcErrorCodes.NOT_RUNNING -> "The REPL is not running."
            RpcErrorCodes.CANCELLED -> "Bridge not available: ${e.message}"
            else -> e.message ?: e.toString()
        }
    }
}

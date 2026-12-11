package dev.jbport.robothub.debug

import dev.jbport.robothub.bridge.BridgeApi
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.BridgeState
import dev.jbport.robothub.bridge.DebugVariableInfo
import dev.jbport.robothub.bridge.DocumentText
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * [DebugBackend] over the Node bridge's `debug.*` methods and notifications (docs/rpc-protocol.md §4 Debugging).
 * Events of other sessions (stale `sessionId`) are dropped; a hub disconnect or bridge restart while a session is
 * active ends it even if the bridge cannot say so.
 */
class BridgeDebugBackend(
    private val api: suspend () -> BridgeApi,
    bridgeEvents: Flow<BridgeEvent>,
    /** True while the bridge runs; only changes after subscription matter. */
    bridgeRunning: Flow<Boolean>,
) : DebugBackend {
    @Volatile private var active = false
    /** Session id of the `debug.start` result; events with another id are not ours. */
    @Volatile private var sessionId: String? = null

    override val events: Flow<DebugEvent> = merge(
        bridgeEvents.mapNotNull { translate(it) },
        bridgeRunning.distinctUntilChanged().drop(1).mapNotNull { running ->
            if (!running) endSession(TerminateReason.DISCONNECTED) else null
        },
    )

    override suspend fun start(file: Path, documents: List<SourceDocument>, breakpoints: Map<Path, List<Int>>, stopOnEntry: Boolean) {
        active = true
        sessionId = null
        try {
            sessionId = call {
                it.debugStart(
                    file.toString(),
                    documents.map { d -> DocumentText(d.path.toString(), d.text) },
                    breakpoints.entries.associate { (f, lines) -> f.toString() to lines },
                    stopOnEntry,
                )
            }
        } catch (e: Exception) {
            active = false
            throw e
        }
    }

    override suspend fun setBreakpoints(file: Path, lines: List<Int>): List<BreakpointState> =
        call { it.debugSetBreakpoints(file.toString(), lines) }.map { BreakpointState(it.line, it.verified) }

    override suspend fun resume() = call { it.debugContinue() }

    override suspend fun step() = call { it.debugStep() }

    override suspend fun pause() = call { it.debugPause() }

    override suspend fun setVariable(name: String, value: String): DebugVariable {
        val v = call { it.debugSetVariable(name, value) }
            ?: throw DebugBackendException(DebugBackendException.Kind.OTHER, "The hub did not report the new value of $name")
        return v.toDebugVariable()
    }

    override suspend fun stop() = call { it.debugStop() }

    private fun translate(e: BridgeEvent): DebugEvent? = when (e) {
        is BridgeEvent.DebugBreakpointLines -> path(e.file)?.let { DebugEvent.BreakpointLines(it, e.lines.toSet()) }
        is BridgeEvent.DebugBreakpoints -> path(e.file)?.let { f ->
            DebugEvent.Breakpoints(f, e.breakpoints.map { BreakpointState(it.line, it.verified) })
        }
        is BridgeEvent.DebugStopped -> if (!active || !ours(e.sessionId)) null else path(e.file)?.let { f ->
            DebugEvent.Stopped(stopReason(e.reason), f, e.line, e.variables.map { it.toDebugVariable() }, e.message)
        }
        is BridgeEvent.DebugTerminated -> if (!ours(e.sessionId)) null else endSession(terminateReason(e.reason))
        is BridgeEvent.ConnectionState -> if (e.state == "disconnected") endSession(TerminateReason.DISCONNECTED) else null
        else -> null
    }

    /** Before the `debug.start` result arrives the id is unknown; accept any then. */
    private fun ours(id: String?): Boolean {
        val mine = sessionId
        return id == null || mine == null || id == mine
    }

    private fun endSession(reason: TerminateReason): DebugEvent? {
        if (!active) return null
        active = false
        return DebugEvent.Terminated(reason)
    }

    private suspend fun <T> call(block: suspend (BridgeApi) -> T): T = try {
        block(api())
    } catch (e: RpcException) {
        throw map(e)
    }

    companion object {
        /** The backend for the IDE's bridge process. */
        fun create(bridge: BridgeService = BridgeService.getInstance()): BridgeDebugBackend =
            BridgeDebugBackend({ bridge.api() }, bridge.events, bridge.state.map { it is BridgeState.Running })

        fun map(e: RpcException): DebugBackendException {
            val kind = when (e.code) {
                RpcErrorCodes.NOT_CONNECTED -> DebugBackendException.Kind.NOT_CONNECTED
                RpcErrorCodes.NOT_SUPPORTED, RpcErrorCodes.METHOD_NOT_FOUND, RpcErrorCodes.NOT_IMPLEMENTED ->
                    DebugBackendException.Kind.NOT_SUPPORTED
                RpcErrorCodes.BUSY -> DebugBackendException.Kind.BUSY
                RpcErrorCodes.COMPILE_ERROR -> DebugBackendException.Kind.COMPILE_ERROR
                RpcErrorCodes.RUN_ERROR -> DebugBackendException.Kind.RUN_ERROR
                RpcErrorCodes.FILE_NOT_FOUND -> DebugBackendException.Kind.FILE_NOT_FOUND
                RpcErrorCodes.NO_DEBUG_SESSION -> DebugBackendException.Kind.NO_SESSION
                RpcErrorCodes.CANCELLED -> DebugBackendException.Kind.UNAVAILABLE
                else -> DebugBackendException.Kind.OTHER
            }
            val message = when (e.code) {
                RpcErrorCodes.METHOD_NOT_FOUND, RpcErrorCodes.NOT_IMPLEMENTED -> "this bridge version cannot debug (${e.message})"
                else -> e.message ?: e.toString()
            }
            return DebugBackendException(kind, message, e)
        }

        fun stopReason(s: String): StopReason = when (s) {
            "entry" -> StopReason.ENTRY
            "breakpoint" -> StopReason.BREAKPOINT
            "step" -> StopReason.STEP
            "pause" -> StopReason.PAUSE
            "exception" -> StopReason.EXCEPTION
            else -> StopReason.OTHER
        }

        fun terminateReason(s: String): TerminateReason = when (s) {
            "finished" -> TerminateReason.FINISHED
            "error" -> TerminateReason.ERROR
            "stopped" -> TerminateReason.STOPPED
            "disconnected" -> TerminateReason.DISCONNECTED
            else -> TerminateReason.OTHER
        }

        private fun path(s: String): Path? = try {
            Path.of(s).normalize()
        } catch (_: InvalidPathException) {
            null
        }

        private fun DebugVariableInfo.toDebugVariable(): DebugVariable =
            DebugVariable(name, value, type, children.map { it.toDebugVariable() })
    }
}

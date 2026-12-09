package dev.jbport.robothub.debug

import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/**
 * One debug session of a program on a Pybricks hub, independent of how the hub is reached (today: the Node
 * bridge's `debug.*` RPC, see [BridgeDebugBackend]). Hub model: line breakpoints on eligible lines only, one
 * frame, a snapshot of locals per stop; step and pause both stop at the next eligible line; no evaluation.
 *
 * Lines are 1-based. Methods throw [DebugBackendException]. One instance serves one session.
 */
interface DebugBackend {
    /**
     * Events of this backend's session, in order. Hot: collect before [start] so nothing is missed
     * (eligible lines arrive while the program compiles).
     */
    val events: Flow<DebugEvent>

    /** Compiles [file] for debugging and starts it; returns once the program runs. [documents] shadow disk content. */
    suspend fun start(file: Path, documents: List<SourceDocument>, breakpoints: Map<Path, List<Int>>, stopOnEntry: Boolean)

    /** Replaces all breakpoints of [file]; returns their verification (all unverified before compiling). */
    suspend fun setBreakpoints(file: Path, lines: List<Int>): List<BreakpointState>

    /** Runs to the next breakpoint. */
    suspend fun resume()

    /** Runs to the next eligible line (the hub has no step into / over / out distinction). */
    suspend fun step()

    /** Stops at the next eligible line the program reaches ([DebugEvent.Stopped] with [StopReason.PAUSE]). */
    suspend fun pause()

    /** Assigns Python literal [value] to local [name] while stopped; returns the variable as the hub now reports it. */
    suspend fun setVariable(name: String, value: String): DebugVariable

    /** Stops the program and ends the session ([DebugEvent.Terminated] follows). */
    suspend fun stop()
}

/** Unsaved editor text for [path] (shadows the file on disk). */
data class SourceDocument(val path: Path, val text: String)

data class DebugVariable(val name: String, val value: String, val type: String, val children: List<DebugVariable> = emptyList()) {
    val hasChildren get() = children.isNotEmpty()
}

data class BreakpointState(val line: Int, val verified: Boolean)

enum class StopReason { ENTRY, BREAKPOINT, STEP, PAUSE, EXCEPTION, OTHER }

enum class TerminateReason { FINISHED, ERROR, STOPPED, DISCONNECTED, OTHER }

sealed interface DebugEvent {
    /** After compiling [file]: the lines the hub can stop on. Breakpoints elsewhere in the file never hit. */
    data class BreakpointLines(val file: Path, val lines: Set<Int>) : DebugEvent

    /** Verification of [file]'s breakpoints changed. */
    data class Breakpoints(val file: Path, val breakpoints: List<BreakpointState>) : DebugEvent

    /** The program is paused at [file]:[line] with a snapshot of its local [variables]. */
    data class Stopped(
        val reason: StopReason,
        val file: Path,
        val line: Int,
        val variables: List<DebugVariable>,
        val message: String? = null,
    ) : DebugEvent

    /** The session is over (program ended, stopped, or the hub went away). */
    data class Terminated(val reason: TerminateReason) : DebugEvent
}

class DebugBackendException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind {
        /** No hub connected. */
        NOT_CONNECTED,
        /** The connected hub cannot debug (not Pybricks), or the backend lacks debugging. */
        NOT_SUPPORTED,
        /** A program, the REPL or another session is already running. */
        BUSY,
        COMPILE_ERROR,
        RUN_ERROR,
        FILE_NOT_FOUND,
        /** No session, or the program is not stopped (continue/step/setVariable). */
        NO_SESSION,
        /** The transport to the hub is not available (e.g. bridge failed). */
        UNAVAILABLE,
        OTHER,
    }
}

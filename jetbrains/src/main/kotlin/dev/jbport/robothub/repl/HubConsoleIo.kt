package dev.jbport.robothub.repl

import dev.jbport.robothub.bridge.BridgeEvent
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Tracks whether the hub's output currently belongs to a REPL session or a program, from `programState`
 * (`mode`) and `connectionState`. `stdout`/`stderr` carry no mode, so every consumer of the ordered event
 * stream keeps its own router. Not thread-safe.
 */
class OutputRouter(replActive: Boolean = false) {
    enum class Target { PROGRAM, REPL }

    var replActive: Boolean = replActive
        private set

    /** Updates the mode; returns where an output event goes, or null for other events. */
    fun route(e: BridgeEvent): Target? {
        when (e) {
            is BridgeEvent.ProgramState -> when {
                e.isRepl -> when (e.state) {
                    "running" -> replActive = true
                    "finished", "error" -> replActive = false
                }
                // A program can only start once the REPL has ended.
                e.state in PROGRAM_ACTIVE -> replActive = false
            }
            is BridgeEvent.ConnectionState -> if (e.state != "connected") replActive = false
            is BridgeEvent.Stdout, is BridgeEvent.Stderr -> return if (replActive) Target.REPL else Target.PROGRAM
            else -> {}
        }
        return null
    }

    private companion object {
        val PROGRAM_ACTIVE = setOf("compiling", "uploading", "running")
    }
}

/** Session-local input history with shell-style Up/Down navigation (the unsent draft is kept). Not thread-safe. */
class InputHistory(private val max: Int = 100) {
    private val items = ArrayList<String>()
    /** -1 = editing the draft below the newest entry. */
    private var index = -1
    private var draft = ""

    val size get() = items.size

    /** Records a sent line (blank lines and repeats of the newest entry are not stored) and resets navigation. */
    fun add(line: String) {
        if (line.isNotBlank() && items.lastOrNull() != line) {
            items.add(line)
            if (items.size > max) items.removeAt(0)
        }
        index = -1
        draft = ""
    }

    /** Up: the next older entry, or null at the oldest one. [current] is saved as the draft when leaving it. */
    fun previous(current: String): String? {
        if (items.isEmpty()) return null
        when {
            index == -1 -> {
                draft = current
                index = items.size - 1
            }
            index > 0 -> index--
            else -> return null
        }
        return items[index]
    }

    /** Down: the next newer entry, then the draft; null when already on the draft. */
    fun next(): String? {
        if (index == -1) return null
        if (index < items.size - 1) return items[++index]
        index = -1
        return draft
    }
}

/**
 * Drops the hub's echo of lines the IDE already shows as user input (MicroPython's REPL and `input()`
 * echo what they read). Output that does not match passes through unchanged; prompt text before the
 * echo (`>>> `, `... `) passes through. A whole unmatched output line clears the expectations.
 * Thread-safe.
 */
class EchoFilter {
    private val pending = ArrayDeque<String>()
    private val held = StringBuilder()
    private var pos = 0

    /** [line] was sent (without its newline); its echo should not be shown again. */
    @Synchronized
    fun expect(line: String) {
        pending.addLast(line)
    }

    @Synchronized
    fun reset() {
        pending.clear()
        held.clear()
        pos = 0
    }

    /** Returns [text] without echoed lines; may hold back a partial match until the next call. */
    @Synchronized
    fun filter(text: String): String {
        if (pending.isEmpty() && held.isEmpty()) return text
        val out = StringBuilder()
        for (c in text) accept(c, out)
        return out.toString()
    }

    private fun accept(c: Char, out: StringBuilder) {
        val exp = pending.firstOrNull()
        if (exp == null) {
            out.append(c)
            return
        }
        if (pos < exp.length) {
            if (c == exp[pos]) {
                held.append(c)
                pos++
                return
            }
        } else if (c == '\r') {
            held.append(c)
            return
        } else if (c == '\n') {
            // Full echo: drop it.
            held.clear()
            pos = 0
            pending.removeFirst()
            return
        }
        // Mismatch: release what was held and look at c again from the start of the expected line.
        val restart = pos > 0
        out.append(held)
        held.clear()
        pos = 0
        if (restart) {
            accept(c, out)
            return
        }
        out.append(c)
        if (c == '\n') pending.clear() // a whole output line that was not the echo: the hub does not echo
    }
}

/**
 * The run console's process input: buffers typed bytes and hands each complete line (with its "\n")
 * to [sink]; Ctrl-C (0x03) and Ctrl-D (0x04) are passed on at once together with anything buffered.
 * [sink] is called on the writing thread (the EDT for console input) and must not block.
 */
class LineBufferingOutputStream(private val sink: (String) -> Unit) : OutputStream() {
    private val buffer = ByteArrayOutputStream()
    @Volatile private var closed = false

    @Synchronized
    override fun write(b: Int) {
        if (closed) return
        buffer.write(b)
        val byte = b and 0xFF
        if (byte == '\n'.code || byte == CTRL_C || byte == CTRL_D) emit()
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        for (i in off until off + len) write(b[i].toInt())
    }

    /** Partial lines wait for their newline (the console flushes after every write). */
    override fun flush() {}

    @Synchronized
    override fun close() {
        closed = true
        buffer.reset()
    }

    private fun emit() {
        val text = buffer.toString(Charsets.UTF_8)
        buffer.reset()
        if (text.isNotEmpty()) sink(text)
    }

    companion object {
        const val CTRL_C = 0x03
        const val CTRL_D = 0x04
    }
}

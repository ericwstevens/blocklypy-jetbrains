package dev.jbport.robothub.debug

import java.nio.file.Path

/**
 * The IDE breakpoints ([B]) of one debug session by file and 1-based line, the lines the hub can stop on
 * (`breakpointLines`), and an optional one-shot "run to cursor" line. Decides which breakpoints are verified
 * (`true`), invalid (`false`) or still unknown (`null`, before the file was compiled). Thread-safe.
 */
class BreakpointRegistry<B : Any> {
    private val lineOf = LinkedHashMap<B, Pair<Path, Int>>()
    private val eligible = HashMap<Path, Set<Int>>()
    private var runTo: Pair<Path, Int>? = null

    /** Adds or moves [bp]; returns its verdict if [file] was already compiled. */
    @Synchronized
    fun add(bp: B, file: Path, line: Int): Boolean? {
        lineOf[bp] = file to line
        return verdict(file, line)
    }

    /** Returns the file [bp] was in, or null if unknown. */
    @Synchronized
    fun remove(bp: B): Path? = lineOf.remove(bp)?.first

    /** Sorted distinct lines to send for [file] (breakpoints plus the run-to line). */
    @Synchronized
    fun lines(file: Path): List<Int> {
        val lines = lineOf.values.filter { it.first == file }.map { it.second }.toMutableSet()
        runTo?.takeIf { it.first == file }?.let { lines += it.second }
        return lines.sorted()
    }

    /** Files with breakpoints and their lines, for `start`. */
    @Synchronized
    fun snapshot(): Map<Path, List<Int>> {
        val files = LinkedHashSet<Path>()
        lineOf.values.forEach { files.add(it.first) }
        runTo?.let { files.add(it.first) }
        return files.associateWith { lines(it) }
    }

    /** The breakpoint at [file]:[line], if any. */
    @Synchronized
    fun find(file: Path, line: Int): B? = lineOf.entries.firstOrNull { it.value == file to line }?.key

    /** Eligible lines of [file] are known: verdicts for every breakpoint in it. */
    @Synchronized
    fun setEligible(file: Path, lines: Set<Int>): List<Pair<B, Boolean>> {
        eligible[file] = lines
        return lineOf.entries.filter { it.value.first == file }.map { it.key to (it.value.second in lines) }
    }

    /**
     * Verification reported by the backend for [file]. `verified == false` means "invalid" only once the file's
     * eligible lines are known (the backend reports false for everything before compiling).
     */
    @Synchronized
    fun applyStates(file: Path, states: List<BreakpointState>): List<Pair<B, Boolean>> {
        val known = eligible.containsKey(file)
        return states.flatMap { s ->
            if (!s.verified && !known) emptyList()
            else lineOf.entries.filter { it.value == file to s.line }.map { it.key to s.verified }
        }
    }

    @Synchronized
    fun verdict(file: Path, line: Int): Boolean? = eligible[file]?.let { line in it }

    /** Sets the one-shot run-to line; returns the files whose lines changed. */
    @Synchronized
    fun setRunTo(file: Path?, line: Int): Set<Path> {
        val old = runTo?.first
        runTo = file?.let { it to line }
        return setOfNotNull(old, file)
    }

    @Synchronized
    fun runTo(): Pair<Path, Int>? = runTo
}

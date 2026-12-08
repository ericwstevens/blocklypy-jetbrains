package dev.jbport.robothub.run

import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The `# LEGO slot:N autostart` magic header (upstream `checkMagicHeaderComment`, src/logic/compile.ts). */
data class MagicHeader(val autostart: Boolean, val slot: Int?) {
    companion object {
        /** How many leading lines may hold the header (upstream reads line 1 only). */
        const val HEADER_LINES = 5

        private val HEADER = Regex("""^\s*#\s*LEGO""", RegexOption.IGNORE_CASE)
        private val AUTOSTART = Regex("""\bautostart\b""", RegexOption.IGNORE_CASE)
        private val SLOT = Regex("""\bslot:\s*(\d{1,2})""", RegexOption.IGNORE_CASE)

        /** Parses one header line; null when it is not a `# LEGO` comment. */
        fun parseLine(line: String): MagicHeader? {
            if (!HEADER.containsMatchIn(line)) return null
            return MagicHeader(AUTOSTART.containsMatchIn(line), SLOT.find(line)?.groupValues?.get(1)?.toIntOrNull())
        }

        /** The first `# LEGO` line among the first [HEADER_LINES] lines of [text]. */
        fun find(text: CharSequence): MagicHeader? =
            text.lineSequence().take(HEADER_LINES).firstNotNullOfOrNull { parseLine(it) }
    }
}

object HubProgramDetector {
    private val HUB_IMPORT = Regex(
        """^\s*(?:from\s+pybricks(?:\.\w+)*\s+import\b|import\s+pybricks\b|from\s+hub\s+import\b|import\s+runloop\b)""",
        RegexOption.MULTILINE,
    )

    /** How much of a file is inspected (imports are at the top). */
    const val SCAN_CHARS = 8_000

    /** A `.py` file is treated as a hub program if it imports Pybricks/HubOS modules or has a `# LEGO` header. */
    fun looksLikeHubProgram(text: CharSequence): Boolean {
        val head = if (text.length > SCAN_CHARS) text.subSequence(0, SCAN_CHARS) else text
        return MagicHeader.find(head) != null || HUB_IMPORT.containsMatchIn(head)
    }
}

/** `File "<name>", line N` frames in hub tracebacks (upstream stdout-python-error-helper.ts). */
object TracebackLinks {
    private val FRAME = Regex("""File "([^"]+)", line (\d+)""")

    /** [start]..[end] (exclusive) is the `File "…", line N` span within the line. [line] is 1-based. */
    data class Frame(val name: String, val line: Int, val start: Int, val end: Int)

    fun parse(text: String): Frame? {
        val m = FRAME.find(text) ?: return null
        val line = m.groupValues[2].toIntOrNull() ?: return null
        return Frame(m.groupValues[1], line, m.range.first, m.range.last + 1)
    }

    /**
     * Local files [name] may refer to, best first: `__main__` → [runFile]; an existing absolute path;
     * relative to the run file's directory; relative to each content root; then as a module name
     * (`pkg.mod` → `pkg/mod.py`, `pkg/__init__.py`). Hub-side absolute paths use the base name.
     */
    fun candidates(name: String, runFile: Path?, roots: List<Path>): List<Path> {
        val out = LinkedHashSet<Path>()
        val norm = name.replace('\\', '/').removePrefix("./")
        if (norm == "__main__.py" || norm == "__main__" || norm == "<stdin>") runFile?.let { out.add(it) }
        val asPath = runCatching { Path.of(name) }.getOrNull()
        if (asPath != null && asPath.isAbsolute) out.add(asPath.normalize())
        val rel = if (norm.startsWith("/")) norm.substringAfterLast('/') else norm
        if (rel.isEmpty()) return out.toList()
        val bases = listOfNotNull(runFile?.parent) + roots
        for (base in bases) out.tryAdd { base.resolve(rel).normalize() }
        if (!rel.endsWith(".py") && !rel.contains('/')) {
            val modPath = rel.replace('.', '/')
            for (base in bases) {
                out.tryAdd { base.resolve("$modPath.py").normalize() }
                out.tryAdd { base.resolve("$modPath/__init__.py").normalize() }
            }
        }
        return out.toList()
    }

    private inline fun MutableSet<Path>.tryAdd(path: () -> Path) {
        try {
            add(path())
        } catch (_: InvalidPathException) {
        }
    }

    fun resolve(name: String, runFile: Path?, roots: List<Path>, exists: (Path) -> Boolean): Path? =
        candidates(name, runFile, roots).firstOrNull(exists)
}

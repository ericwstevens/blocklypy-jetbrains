package dev.jbport.robothub.bridge

import com.intellij.openapi.diagnostic.logger
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A parsed `node --version` (`v22.11.0`). The bridge needs [MIN_MAJOR] or newer. */
data class NodeVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<NodeVersion> {
    val isSupported: Boolean get() = major >= MIN_MAJOR

    override fun compareTo(other: NodeVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "v$major.$minor.$patch"

    companion object {
        const val MIN_MAJOR = 22
        private val PATTERN = Regex("""^\s*v?(\d+)\.(\d+)\.(\d+)""", RegexOption.MULTILINE)

        /** First `vX.Y.Z` line of [output] (wrappers may print other lines first), or null. */
        fun parse(output: String?): NodeVersion? {
            val m = PATTERN.find(output ?: return null) ?: return null
            val (major, minor, patch) = m.destructured
            return NodeVersion(major.toIntOrNull() ?: return null, minor.toIntOrNull() ?: return null, patch.toIntOrNull() ?: return null)
        }
    }
}

/** Result of [BridgeLocator.resolveNode]. */
sealed interface NodeResolution {
    data class Found(val node: File, val version: NodeVersion) : NodeResolution

    /** [configured]: the settings path that is not an executable file; null: auto-detect found no `node` at all. */
    data class Missing(val configured: String?) : NodeResolution

    /** A `node` that is older than 22, or ([version] null) whose `--version` failed or printed something unexpected. */
    data class Unsupported(val node: File, val version: NodeVersion?) : NodeResolution

    /** One user-facing sentence for the notification and the tool window status. */
    fun describe(): String = when (this) {
        is Found -> "Using Node.js $version at ${node.path}."
        is Missing -> if (configured != null) {
            "The Node.js path in the settings is not an executable file: $configured."
        } else {
            "No Node.js was found on the PATH or in the usual nvm, Homebrew and Volta locations."
        }
        is Unsupported -> if (version != null) {
            "Found Node.js $version at ${node.path}."
        } else {
            "Could not read the version of ${node.path} (node --version failed)."
        }
    }
}

/**
 * Runs `node --version` once per resolved executable (cached by real path and modification time, so an in-place
 * upgrade is noticed). Blocking: call off the EDT. Owned by [BridgeService].
 */
class NodeVersionProbe(private val run: (File) -> String? = ::runNodeVersion) {
    private class Probed(val version: NodeVersion?)

    private val cache = ConcurrentHashMap<String, Probed>()

    fun version(node: File): NodeVersion? = cache.computeIfAbsent(cacheKey(node)) { Probed(NodeVersion.parse(run(node))) }.version

    private fun cacheKey(node: File): String = runCatching {
        val real = node.toPath().toRealPath()
        "$real@${Files.getLastModifiedTime(real).toMillis()}"
    }.getOrDefault(node.absolutePath)

    companion object {
        private val LOG = logger<NodeVersionProbe>()
        private const val TIMEOUT_S = 10L

        /** stdout of `node --version`, or null if it could not be run or did not exit 0 in time. */
        fun runNodeVersion(node: File): String? {
            return try {
                val process = ProcessBuilder(node.absolutePath, "--version")
                    .redirectErrorStream(true)
                    .start()
                runCatching { process.outputStream.close() }
                // The output is one short line, so it fits the pipe buffer: wait first (with a timeout), then read.
                if (!process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    LOG.info("${node.path} --version did not exit within ${TIMEOUT_S}s")
                    return null
                }
                val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (process.exitValue() != 0) {
                    LOG.info("${node.path} --version exited with ${process.exitValue()}: ${output.take(200)}")
                    null
                } else {
                    output
                }
            } catch (e: Exception) {
                LOG.info("${node.path} --version failed: ${e.message}")
                null
            }
        }
    }
}

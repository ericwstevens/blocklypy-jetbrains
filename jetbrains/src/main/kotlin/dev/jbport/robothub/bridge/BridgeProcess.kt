package dev.jbport.robothub.bridge

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Finds the `node` binary ([nodeCandidates], [resolveNode]) and `bridge.js` ([findBridgeScript]). */
object BridgeLocator {
    const val NODE_ENV = "JBPORT_NODE"
    const val BRIDGE_ENV = "JBPORT_BRIDGE_JS"
    const val BRIDGE_PROPERTY = "jbport.bridge.js"

    /** Where build.gradle.kts puts `dist/bridge-pkg` inside the installed plugin directory. */
    const val PACKAGED_BRIDGE = "bridge/dist/bridge.js"

    /** First executable of [nodeCandidates], without a version check (tests and tools). */
    fun findNode(path: String? = System.getenv("PATH"), env: (String) -> String? = System::getenv): File? =
        nodeCandidates(path, env).firstOrNull { it.isFile && it.canExecute() }

    /** `$JBPORT_NODE`, then `node` on PATH, then common nvm (newest first) / Homebrew / Volta / system locations. */
    internal fun nodeCandidates(path: String?, env: (String) -> String?): Sequence<File> = sequence {
        env(NODE_ENV)?.takeIf { it.isNotBlank() }?.let { yield(File(it)) }
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "node.exe" else "node"
        path?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach { yield(File(it, exe)) }
        val home = System.getProperty("user.home")
        env("NVM_BIN")?.let { yield(File(it, exe)) }
        File(home, ".nvm/versions/node").listFiles()
            ?.sortedWith(compareByDescending<File> { versionKey(it.name) })
            ?.forEach { yield(File(it, "bin/$exe")) }
        yield(File("/opt/homebrew/bin/node"))
        yield(File("/usr/local/bin/node"))
        yield(File(home, ".volta/bin/node"))
        yield(File("/usr/bin/node"))
    }

    private fun versionKey(name: String): Long =
        name.removePrefix("v").split('.').take(3).map { it.toLongOrNull() ?: 0 }
            .fold(0L) { acc, n -> acc * 100_000 + n }

    /**
     * The Node.js to run the bridge with. A non-blank [override] (settings) is the only one tried. Otherwise the first
     * of [candidates] that is an executable Node 22+; if none is, the first executable found is reported as
     * [NodeResolution.Unsupported]. [versionOf] runs `node --version` (blocking, see [NodeVersionProbe]).
     */
    fun resolveNode(override: String?, candidates: Sequence<File>, versionOf: (File) -> NodeVersion?): NodeResolution {
        if (!override.isNullOrBlank()) {
            val node = File(override.trim())
            if (!node.isFile || !node.canExecute()) return NodeResolution.Missing(override.trim())
            val version = versionOf(node)
            return if (version != null && version.isSupported) NodeResolution.Found(node, version) else NodeResolution.Unsupported(node, version)
        }
        var firstUnsupported: NodeResolution.Unsupported? = null
        for (node in candidates.filter { it.isFile && it.canExecute() }.distinctBy { canonical(it) }) {
            val version = versionOf(node)
            if (version != null && version.isSupported) return NodeResolution.Found(node, version)
            if (firstUnsupported == null) firstUnsupported = NodeResolution.Unsupported(node, version)
        }
        return firstUnsupported ?: NodeResolution.Missing(null)
    }

    private fun canonical(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    /**
     * Lookup order: [override] (settings; when set, nothing else is tried) → system property `jbport.bridge.js`
     * ([property], `runIde -PdevBridge`) → `$JBPORT_BRIDGE_JS` ([env]) → the copy shipped in the plugin ([packaged]).
     */
    fun findBridgeScript(
        override: String? = null,
        property: String? = System.getProperty(BRIDGE_PROPERTY),
        env: String? = System.getenv(BRIDGE_ENV),
        packaged: () -> File? = ::packagedBridgeScript,
    ): File? {
        if (!override.isNullOrBlank()) return File(override.trim()).takeIf { it.isFile }
        listOfNotNull(property, env).filter { it.isNotBlank() }.map { File(it.trim()) }.firstOrNull { it.isFile }?.let { return it }
        return packaged()?.takeIf { it.isFile }
    }

    /** `<plugin dir>/bridge/dist/bridge.js` of the installed plugin (or the runIde / test sandbox), if present. */
    fun packagedBridgeScript(): File? =
        pluginDirectory(PathManager.getJarForClass(BridgeLocator::class.java))?.resolve(PACKAGED_BRIDGE)?.toFile()?.takeIf { it.isFile }

    /**
     * The plugin directory, from the jar this class was loaded from (`<plugin dir>/lib/<jar>`, or `lib/modules/<jar>`).
     * Found this way rather than through the plugin descriptor (`PluginManagerCore.getPlugin` and friends are
     * internal API in 2026.3), and it needs no plugin ID. Null when the classes do not come from a plugin jar.
     */
    internal fun pluginDirectory(classJar: Path?): Path? =
        generateSequence(classJar?.parent) { it.parent }.take(2)
            .firstOrNull { it.fileName?.toString() == "lib" }?.parent
}

/**
 * One running `node bridge.js` child: stdio JSON-RPC connection, stderr relay and clean shutdown
 * (docs/rpc-protocol.md §2). Not a service; owned by [BridgeService] (and tests).
 */
class BridgeProcess private constructor(
    val process: Process,
    val connection: RpcConnection,
    private val scope: CoroutineScope,
    private val stderrTail: ArrayDeque<String>,
) {
    val api = BridgeApi(connection)

    fun stderrTail(): List<String> = synchronized(stderrTail) { stderrTail.toList() }

    /** Waits for the process to exit (cancellable) and returns the exit code. */
    suspend fun awaitExit(): Int = runInterruptible { process.waitFor() }

    /** `shutdown` request, close stdin, wait for exit, then destroy. Returns the exit code (or null if killed). */
    suspend fun shutdown(requestTimeoutMs: Long = 3_000, exitTimeoutMs: Long = 7_000): Int? {
        if (process.isAlive) runCatching { api.shutdown(requestTimeoutMs) }.onFailure { LOG.info("bridge shutdown request: ${it.message}") }
        connection.close()
        val code = withTimeoutOrNull(exitTimeoutMs) { awaitExit() }
        if (code == null) destroy()
        scope.cancel()
        return code
    }

    fun destroy() {
        connection.close()
        process.destroy()
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        scope.cancel()
    }

    companion object {
        private val LOG = logger<BridgeProcess>()
        private const val TAIL_LINES = 50

        /** Spawns the bridge (blocking; call on a background thread). */
        fun start(
            node: File,
            script: File,
            args: List<String>,
            parentScope: CoroutineScope,
            env: Map<String, String> = emptyMap(),
            onRequest: RpcRequestHandler,
            onNotification: RpcNotificationHandler,
            onStderr: (String) -> Unit = { LOG.info("bridge: $it") },
        ): BridgeProcess {
            val pb = ProcessBuilder(listOf(node.absolutePath, script.absolutePath) + args)
            script.absoluteFile.parentFile?.parentFile?.let { pb.directory(it) }
            pb.environment().putAll(env)
            val process = pb.start()
            val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext.job))
            val tail = ArrayDeque<String>()
            Thread({
                try {
                    process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        synchronized(tail) {
                            tail.addLast(line)
                            if (tail.size > TAIL_LINES) tail.removeFirst()
                        }
                        onStderr(line)
                    }
                } catch (_: Exception) {
                }
            }, "bridge-stderr-${process.pid()}").apply { isDaemon = true }.start()
            val conn = RpcConnection(process.inputStream, process.outputStream, scope, "bridge-rpc-${process.pid()}", onRequest, onNotification)
            return BridgeProcess(process, conn.start(), scope, tail)
        }
    }
}

package dev.jbport.robothub.pip

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

/** What we know about the `pybricks` distribution in one interpreter. */
sealed interface PybricksStatus {
    data class Installed(val version: String) : PybricksStatus
    data object Missing : PybricksStatus
    /** The check itself failed (interpreter broken, timeout, …): never nag the user about it. */
    data class Unknown(val reason: String) : PybricksStatus
}

/** Upstream `pip-check.ts` dialog: Install vs Upgrade. */
data class InstallPrompt(val title: String, val message: String, val button: String)

enum class EnsureDecision { SKIP, MARK_SILENTLY, ASK }

/**
 * Pure parts of the pip helper (upstream `src/extension/pip-check.ts`): commands, output parsing and decisions.
 * The interpreter is run directly (`<python> -m pip …`), never through a shell.
 */
object PybricksPip {
    const val PACKAGE = "pybricks"
    private const val MARKER = "PYBRICKS_VERSION="

    /**
     * Prints `PYBRICKS_VERSION=<version>` (empty when not installed). Uses the installed distributions' metadata
     * (Python 3.8+), so a folder named `pybricks` in the working directory does not count.
     */
    const val VERSION_SCRIPT =
        "import importlib.metadata as m; " +
            "d = {(x.metadata['Name'] or '').lower(): x.version for x in m.distributions()}; " +
            "print('$MARKER' + d.get('pybricks', ''))"

    fun versionCommand(python: String): List<String> = listOf(python, "-c", VERSION_SCRIPT)

    /** Upstream: `"<python>" -m pip install --upgrade pybricks`. */
    fun installCommand(python: String): List<String> = listOf(python, "-m", "pip", "install", "--upgrade", PACKAGE)

    fun parseVersionOutput(exitCode: Int, stdout: String, stderr: String = ""): PybricksStatus {
        val line = stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(MARKER) }
        if (exitCode != 0 || line == null) {
            return PybricksStatus.Unknown(errorSummary(stderr.ifBlank { stdout }) ?: "exit code $exitCode")
        }
        val version = line.removePrefix(MARKER).trim()
        return if (version.isEmpty()) PybricksStatus.Missing else PybricksStatus.Installed(version)
    }

    fun prompt(installedVersion: String?): InstallPrompt = if (installedVersion != null) {
        InstallPrompt("Upgrade Pybricks Package", "Pybricks package $installedVersion detected. Upgrade to the latest version?", "Upgrade")
    } else {
        InstallPrompt("Install Pybricks Package", "Pybricks package not found in the active environment. Install now?", "Install")
    }

    /** Upstream `ensurePybricksOnce`: ask at most once per IDE; an installed package marks the flag silently. */
    fun ensureDecision(alreadyAsked: Boolean, status: PybricksStatus?): EnsureDecision = when {
        alreadyAsked -> EnsureDecision.SKIP
        status is PybricksStatus.Installed -> EnsureDecision.MARK_SILENTLY
        status is PybricksStatus.Missing -> EnsureDecision.ASK
        else -> EnsureDecision.SKIP
    }

    /** Balloon text after a successful pip run; null when the package still isn't there. */
    fun resultMessage(before: PybricksStatus?, after: PybricksStatus?, sdkName: String): String? {
        val now = (after as? PybricksStatus.Installed)?.version ?: return null
        val was = (before as? PybricksStatus.Installed)?.version
        return when {
            was == null -> "Installed pybricks $now in $sdkName."
            was == now -> "pybricks $now in $sdkName is already the latest version."
            else -> "Upgraded pybricks from $was to $now in $sdkName."
        }
    }

    /** Last meaningful line of pip's output (`ERROR: …`, `No module named pip`, …). */
    fun errorSummary(output: String): String? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return (lines.lastOrNull { it.startsWith("ERROR:") } ?: lines.lastOrNull())?.take(300)
    }

    /** `from pybricks…` / `import pybricks…` at the start of a line. */
    private val IMPORT_RE = Regex("""^[ \t]*(from[ \t]+pybricks\b|import[ \t]+(?:[\w.]+[ \t]*,[ \t]*)*pybricks\b)""", RegexOption.MULTILINE)

    fun importsPybricks(text: CharSequence): Boolean = IMPORT_RE.containsMatchIn(text)

    /** Runs [command] off the EDT; the process is killed when the coroutine is cancelled. */
    suspend fun run(command: List<String>, timeoutMs: Int): ProcessOutput = withContext(Dispatchers.IO) {
        val cmd = GeneralCommandLine(command)
            .withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withEnvironment("PIP_DISABLE_PIP_VERSION_CHECK", "1")
            .withEnvironment("PYTHONIOENCODING", "utf-8")
            .withEnvironment("PYTHONUTF8", "1")
            // Not the project folder: `python -c` puts the working directory on sys.path.
            .withWorkingDirectory(File(System.getProperty("java.io.tmpdir")).toPath())
        val handler = CapturingProcessHandler(cmd)
        val registration = coroutineContext.job.invokeOnCompletion { if (it != null) handler.destroyProcess() }
        try {
            runInterruptible { handler.runProcess(timeoutMs, true) }
        } finally {
            registration.dispose()
        }
    }

    suspend fun detect(python: String): PybricksStatus = try {
        val out = run(versionCommand(python), 30_000)
        if (out.isTimeout) PybricksStatus.Unknown("timed out") else parseVersionOutput(out.exitCode, out.stdout, out.stderr)
    } catch (e: com.intellij.execution.ExecutionException) {
        PybricksStatus.Unknown(e.message ?: "cannot run $python")
    }
}

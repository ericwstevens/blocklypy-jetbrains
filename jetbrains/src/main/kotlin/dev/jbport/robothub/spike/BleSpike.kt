package dev.jbport.robothub.spike

import com.intellij.ide.AppLifecycleListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Phase 0 Bluetooth permission spike: spawn Node from the IDE process and run
 * tools/hw-tests/ble-spike.js, to prove a Node child of PyCharm can use Bluetooth on macOS.
 *
 * Configured by environment variables (the spike is launched by scripts, not by users):
 *  - JBPORT_NODE: node binary (default: "node" on PATH)
 *  - JBPORT_SPIKE_SCRIPT: path to ble-spike.js (or dist/bridge.js)
 *  - JBPORT_SPIKE_ARGS: optional space-separated arguments, replacing the default "<seconds>"
 *  - JBPORT_SPIKE_OUT: if set, the spike runs automatically at startup and writes its output here
 */
object BleSpike {
    fun run(seconds: Int = 30): String {
        val node = System.getenv("JBPORT_NODE") ?: "node"
        val script = System.getenv("JBPORT_SPIKE_SCRIPT") ?: return "JBPORT_SPIKE_SCRIPT not set"
        val args = System.getenv("JBPORT_SPIKE_ARGS")?.split(' ')?.filter { it.isNotBlank() } ?: listOf(seconds.toString())
        val pb = ProcessBuilder(listOf(node, script) + args).redirectErrorStream(true)
        File(script).parentFile?.parentFile?.let { pb.directory(it) }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor(seconds + 15L, TimeUnit.SECONDS)
        val exit = if (proc.isAlive) { proc.destroyForcibly(); "timeout" } else proc.exitValue().toString()
        return "ide.pid=${ProcessHandle.current().pid()} node.exit=$exit\n$out"
    }

    fun runAndReport(project: Project?) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching { run() }.getOrElse { "spike failed: $it" }
            thisLogger().info("BLE spike result:\n$result")
            System.getenv("JBPORT_SPIKE_OUT")?.let { File(it).writeText(result) }
            NotificationGroupManager.getInstance().getNotificationGroup("Robot Hub")
                .createNotification("BLE spike", result.lines().take(6).joinToString("<br>"), NotificationType.INFORMATION)
                .notify(project)
        }
    }
}

class BleSpikeStartupListener : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        if (System.getenv("JBPORT_SPIKE_OUT") != null) BleSpike.runAndReport(null)
    }
}

class RunBleSpikeAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) = BleSpike.runAndReport(e.project)
}

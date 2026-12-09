package dev.jbport.robothub.debug

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import dev.jbport.robothub.run.LegoHubRunConfiguration
import dev.jbport.robothub.run.LegoHubRunService
import dev.jbport.robothub.run.LegoHubRunState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job

/**
 * Debug ▸ for LEGO Hub run configurations: an XDebugger session ([PybricksDebugProcess]) over the bridge's
 * `debug.*` methods, with the regular run console (program output, input, traceback links).
 */
class LegoHubDebugRunner : GenericProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = RUNNER_ID

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is LegoHubRunConfiguration

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        val hubState = state as? LegoHubRunState ?: return null
        val file = hubState.programFile()
        val project = environment.project
        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                val parent = LegoHubRunService.getInstance(project).cs
                val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
                val process = PybricksDebugProcess(session, BridgeDebugBackend.create(), scope)
                val console = hubState.createConsole(file)
                val handler = hubState.createHandler(file, process.launcher)
                console.attachToProcess(handler)
                process.attach(handler, console)
                return process
            }
        }
        return XDebuggerManager.getInstance(project).newSessionBuilder(starter)
            .environment(environment)
            .startSession()
            .runContentDescriptor
    }

    companion object {
        const val RUNNER_ID = "LegoHubDebugRunner"
    }
}

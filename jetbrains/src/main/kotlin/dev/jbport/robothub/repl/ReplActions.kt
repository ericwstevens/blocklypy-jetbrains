package dev.jbport.robothub.repl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware

/** REPL tab toolbar actions; they act on the project's [HubReplService]. */
abstract class ReplAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val repl = e.project?.let { HubReplService.getInstance(it) }
        e.presentation.isEnabled = repl != null && isEnabled(repl.state.value)
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { perform(HubReplService.getInstance(it)) }
    }

    protected abstract fun isEnabled(s: HubReplService.State): Boolean
    protected abstract fun perform(repl: HubReplService)
}

class OpenReplAction : ReplAction() {
    override fun isEnabled(s: HubReplService.State) = s.connected && s.status == HubReplService.Status.CLOSED
    override fun perform(repl: HubReplService) = repl.open()
}

class CloseReplAction : ReplAction() {
    override fun isEnabled(s: HubReplService.State) =
        s.status == HubReplService.Status.OPEN || s.status == HubReplService.Status.OPENING
    override fun perform(repl: HubReplService) = repl.close()
}

class InterruptReplAction : ReplAction() {
    override fun isEnabled(s: HubReplService.State) = s.canType
    override fun perform(repl: HubReplService) = repl.interrupt()
}

class ClearReplAction : ReplAction() {
    override fun isEnabled(s: HubReplService.State) = true
    override fun perform(repl: HubReplService) = repl.clear()
}

package dev.jbport.robothub.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.toolwindow.HubPanel

private val session get() = HubSessionService.getInstance()

/** Start/stop scanning for hubs (starts the bridge if needed). */
class ScanToggleAction : ToggleAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun isSelected(e: AnActionEvent): Boolean = session.state.value.scanning

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (state) session.startScan() else session.stopScan()
    }
}

/** Connect to the hub selected in the tool window. */
class ConnectAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val device = e.getData(HubPanel.SELECTED_DEVICE)
        val s = session.state.value
        e.presentation.isEnabled = device != null &&
            !(s.activeDevice?.deviceId == device.deviceId && s.connection != ConnectionPhase.DISCONNECTED)
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(HubPanel.SELECTED_DEVICE)?.let { session.connect(it.deviceId) }
    }
}

class DisconnectAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = session.state.value.connection != ConnectionPhase.DISCONNECTED
    }

    override fun actionPerformed(e: AnActionEvent) = session.disconnect()
}

/** Stops the program running on the connected hub. */
class StopProgramAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = session.state.value.connection == ConnectionPhase.CONNECTED
    }

    override fun actionPerformed(e: AnActionEvent) {
        session.stopProgram()
    }
}

class RestartBridgeAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) = session.restartBridge()
}

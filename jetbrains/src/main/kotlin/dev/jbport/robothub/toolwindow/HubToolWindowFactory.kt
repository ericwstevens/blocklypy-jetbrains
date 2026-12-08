package dev.jbport.robothub.toolwindow

import com.intellij.ide.ActivityTracker
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.content.ContentFactory
import dev.jbport.robothub.bridge.DeviceInfo
import dev.jbport.robothub.hub.BridgeStatus
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.DeviceEntry
import dev.jbport.robothub.hub.HubLabels
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.hub.HubUiState
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

/** The "LEGO Hub" tool window. Creating it (first show) starts the bridge in the background. */
class HubToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = HubPanel()
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        HubSessionService.getInstance().ensureStarted()
    }

    companion object {
        const val ID = "LEGO Hub"
    }
}

class HubPanel : SimpleToolWindowPanel(true, true), UiDataProvider, Disposable {
    private val session = HubSessionService.getInstance()
    private val listModel = CollectionListModel<DeviceEntry>()
    private val list = JBList(listModel)
    private val banner = EditorNotificationPanel(EditorNotificationPanel.Status.Error)

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = DeviceRenderer()
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val entry = list.selectedValue ?: return false
                if (!entry.connected) session.connect(entry.info.deviceId)
                return true
            }
        }.installOn(list)
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) list.selectedValue?.takeIf { !it.connected }?.let { session.connect(it.info.deviceId) }
            }
        })

        banner.createActionLabel("Restart bridge") { session.restartBridge() }
        banner.isVisible = false

        val group = ActionManager.getInstance().getAction(TOOLBAR_GROUP) as ActionGroup
        val toolbar = ActionManager.getInstance().createActionToolbar("RobotHubToolWindow", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(JPanel(BorderLayout()).apply {
            add(banner, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER)
        })

        session.observe(this, ::render)
    }

    private fun render(s: HubUiState) {
        banner.isVisible = s.bridge == BridgeStatus.FAILED || s.bridge == BridgeStatus.RESTARTING
        banner.text = when (s.bridge) {
            BridgeStatus.FAILED -> "Bridge failed: ${s.bridgeReason ?: "unknown error"}"
            BridgeStatus.RESTARTING -> "Bridge restarting: ${s.bridgeReason ?: ""}"
            else -> ""
        }

        val selectedId = list.selectedValue?.info?.deviceId
        if (listModel.items != s.devices) {
            listModel.replaceAll(s.devices)
            val index = s.devices.indexOfFirst { it.info.deviceId == selectedId }
            if (index >= 0) list.selectedIndex = index
        }
        list.emptyText.text = when {
            s.bridge == BridgeStatus.STOPPED || s.bridge == BridgeStatus.STARTING -> "Starting bridge…"
            s.bridge == BridgeStatus.FAILED -> "Bridge not running"
            s.bridge == BridgeStatus.RESTARTING -> "Bridge restarting…"
            s.scanning -> "No hubs found — is the hub on?"
            else -> "Click Scan to look for hubs"
        }
        list.repaint()
        ActivityTracker.getInstance().inc() // refresh toolbar enablement
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[SELECTED_DEVICE] = list.selectedValue?.info
    }

    override fun dispose() {}

    private class DeviceRenderer : ColoredListCellRenderer<DeviceEntry>() {
        override fun customizeCellRenderer(list: JList<out DeviceEntry>, value: DeviceEntry?, index: Int, selected: Boolean, hasFocus: Boolean) {
            val entry = value ?: return
            val d = entry.info
            append(HubLabels.name(d), if (entry.connected) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            append("  ${HubLabels.type(d)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            HubLabels.rssi(d)?.let { append("  $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
            when (entry.phase) {
                ConnectionPhase.CONNECTED -> append("  ● connected", CONNECTED_ATTRIBUTES)
                ConnectionPhase.CONNECTING -> append("  ○ connecting…", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                ConnectionPhase.DISCONNECTED -> {}
            }
            toolTipText = d.deviceId
        }
    }

    companion object {
        const val TOOLBAR_GROUP = "dev.jbport.robothub.HubToolbar"
        val SELECTED_DEVICE: DataKey<DeviceInfo> = DataKey.create("dev.jbport.robothub.selectedDevice")
        private val CONNECTED_ATTRIBUTES = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0x2E7D32, 0x6CC070))
    }
}

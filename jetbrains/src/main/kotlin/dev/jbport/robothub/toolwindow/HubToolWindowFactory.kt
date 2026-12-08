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
import com.intellij.ui.JBSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.TitledSeparator
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.content.ContentFactory
import com.intellij.openapi.application.EDT
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.DeviceInfo
import dev.jbport.robothub.datalog.DatalogPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.jbport.robothub.bridge.SlotInfo
import dev.jbport.robothub.hub.BridgeStatus
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.DeviceEntry
import dev.jbport.robothub.hub.HubLabels
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.hub.HubUiState
import dev.jbport.robothub.repl.ReplPanel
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
        val factory = ContentFactory.getInstance()
        val panel = HubPanel()
        val content = factory.createContent(panel, "Hub", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        val repl = ReplPanel(project)
        val replContent = factory.createContent(repl, "REPL", false)
        replContent.setDisposer(repl)
        replContent.preferredFocusableComponent = repl.preferredFocus
        toolWindow.contentManager.addContent(replContent)
        addDatalog(project, toolWindow)
        HubSessionService.getInstance().ensureStarted()
    }

    /** "Datalog" tab: the JCEF page is created when the tab is first selected and disposed with the tab. */
    private fun addDatalog(project: Project, toolWindow: ToolWindow) {
        val datalog = DatalogPanel(project)
        val content = ContentFactory.getInstance().createContent(datalog, "Datalog", false)
        content.setDisposer(datalog)
        val manager = toolWindow.contentManager
        manager.addContent(content)
        manager.addContentManagerListener(object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                if (event.content === content && event.operation == ContentManagerEvent.ContentOperation.add) datalog.activate()
            }
        })
        if (manager.selectedContent === content) datalog.activate()
        // Upstream focuses the Datalog view when a plot with data columns starts; here only in the focused project
        // and without taking focus from the editor.
        BridgeService.getInstance().addListener(datalog) { e ->
            if (e is BridgeEvent.Plot && e.kind == "start" && (e.columns?.size ?: 0) > 1) {
                withContext(Dispatchers.EDT) {
                    if (project.isDisposed || IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project != project) return@withContext
                    toolWindow.show { if (content.manager != null) manager.setSelectedContent(content, false) }
                }
            }
        }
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
    private val slotModel = CollectionListModel<SlotInfo>()
    private val slotList = JBList(slotModel)
    private val slotsPanel = JPanel(BorderLayout())
    private val splitter = JBSplitter(true, "dev.jbport.robothub.slotsSplitter", 0.6f)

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
        splitter.firstComponent = ScrollPaneFactory.createScrollPane(list, true)
        setContent(JPanel(BorderLayout()).apply {
            add(banner, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
        })
        initSlots()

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
        renderSlots(s)
        ActivityTracker.getInstance().inc() // refresh toolbar enablement
    }

    /** HubOS "Slots" section: hidden for Pybricks hubs and while disconnected. */
    private fun initSlots() {
        slotList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        slotList.cellRenderer = SlotRenderer()
        slotList.emptyText.text = "Loading slots…"
        PopupHandler.installPopupMenu(slotList, SLOTS_GROUP, "RobotHubSlots")
        val group = ActionManager.getInstance().getAction(SLOTS_GROUP) as ActionGroup
        val toolbar = ActionManager.getInstance().createActionToolbar("RobotHubSlotsToolbar", group, true)
        toolbar.targetComponent = this
        val header = JPanel(BorderLayout()).apply {
            add(TitledSeparator("Slots"), BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        slotsPanel.add(header, BorderLayout.NORTH)
        slotsPanel.add(ScrollPaneFactory.createScrollPane(slotList, true), BorderLayout.CENTER)
    }

    private fun renderSlots(s: HubUiState) {
        val show = s.isHubOs
        if (show && splitter.secondComponent == null) splitter.secondComponent = slotsPanel
        if (!show && splitter.secondComponent != null) splitter.secondComponent = null
        if (!show) return
        val slots = s.slots.orEmpty()
        if (slotModel.items != slots) {
            val selected = slotList.selectedValue?.slot
            slotModel.replaceAll(slots)
            val index = slots.indexOfFirst { it.slot == selected }
            if (index >= 0) slotList.selectedIndex = index
        }
        slotList.emptyText.text = s.slotsError?.let { "Slots unavailable: $it" } ?: if (s.slots == null) "Loading slots…" else "No slots"
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[SELECTED_DEVICE] = list.selectedValue?.info
        sink[SELECTED_SLOT] = slotList.selectedValue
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

    private class SlotRenderer : ColoredListCellRenderer<SlotInfo>() {
        override fun customizeCellRenderer(list: JList<out SlotInfo>, value: SlotInfo?, index: Int, selected: Boolean, hasFocus: Boolean) {
            val slot = value ?: return
            append("%2d  ".format(slot.slot), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            if (slot.used) {
                append(slot.name?.takeIf { it.isNotBlank() } ?: "(unnamed)", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                slot.size?.let { append("  ${formatSize(it)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
            } else {
                // HubOS cannot list slots: the bridge only knows what it uploaded, moved or cleared.
                append("—", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = "No program uploaded from this IDE session (the hub may still hold one)"
                return
            }
            toolTipText = null
        }

        private fun formatSize(bytes: Int) = if (bytes < 1024) "$bytes B" else "%.1f KB".format(bytes / 1024.0)
    }

    companion object {
        const val SLOTS_GROUP = "dev.jbport.robothub.SlotsGroup"
        val SELECTED_SLOT: DataKey<SlotInfo> = DataKey.create("dev.jbport.robothub.selectedSlot")
        const val TOOLBAR_GROUP = "dev.jbport.robothub.HubToolbar"
        val SELECTED_DEVICE: DataKey<DeviceInfo> = DataKey.create("dev.jbport.robothub.selectedDevice")
        private val CONNECTED_ATTRIBUTES = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0x2E7D32, 0x6CC070))
    }
}

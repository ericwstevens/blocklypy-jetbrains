package dev.jbport.robothub.devicenotifications

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.DeviceNotificationField
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.settings.HubSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JComponent

/** Pure parts of upstream `PromptDeviceNotificationPlotFilter` (src/commands/device-notifications.ts). */
object DeviceNotificationFilter {
    const val NO_NOTIFICATIONS = "No device notifications received yet from the connected hub."

    /** Upstream: `picks.map((r) => r.description).join(', ')`. */
    fun join(selected: List<DeviceNotificationField>): String = selected.joinToString(", ") { it.label }

    /** Consecutive runs of one group (upstream adds a separator whenever the group changes). */
    fun groups(fields: List<DeviceNotificationField>): List<Pair<String, List<DeviceNotificationField>>> {
        val out = mutableListOf<Pair<String, MutableList<DeviceNotificationField>>>()
        for (f in fields) {
            if (out.lastOrNull()?.first != f.group) out += f.group to mutableListOf()
            out.last().second += f
        }
        return out
    }
}

/**
 * Device-notification plot filter: the *Choose Device Notification Fields to Plot…* flow and the balloon for the
 * bridge's `command` → `promptDeviceNotificationPlotFilter`. App-level like the bridge; balloons and dialogs go to
 * the focused project.
 */
@Service(Service.Level.APP)
class DeviceNotificationsService(private val cs: CoroutineScope) {
    init {
        cs.launch {
            BridgeService.getInstance().events.collect { e ->
                if (e is BridgeEvent.Command && e.command == BridgeEvent.PROMPT_DEVICE_NOTIFICATION_PLOT_FILTER) {
                    withContext(Dispatchers.EDT) { showPromptBalloon() }
                }
            }
        }
    }

    private fun showPromptBalloon() {
        val project = activeProject() ?: return
        group().createNotification("Choose which device notification values to plot", NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring("Choose Fields…") { chooseFields(project) })
            .notify(project)
    }

    /** `deviceNotifications.fields` → grouped multi-select → settings + `deviceNotifications.setFilter`. */
    fun chooseFields(project: Project) {
        cs.launch {
            try {
                val api = BridgeService.getInstance().api()
                val result = api.deviceNotificationsFields()
                if (result.fields.isEmpty()) {
                    notify(project, DeviceNotificationFilter.NO_NOTIFICATIONS, NotificationType.INFORMATION)
                    return@launch
                }
                val selected = withContext(Dispatchers.EDT) {
                    if (project.isDisposed) null else DeviceNotificationFieldsDialog(project, result.fields).ask()
                } ?: return@launch
                val filter = DeviceNotificationFilter.join(selected)
                HubSettings.getInstance().rememberPlotFilter(filter)
                api.deviceNotificationsSetFilter(filter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                val message = if (e.code == RpcErrorCodes.NOT_CONNECTED) "Connect a hub first." else e.message ?: e.toString()
                thisLogger().info("Device notification fields: $e")
                notify(project, "Could not choose device notification fields: $message", NotificationType.WARNING)
            }
        }
    }

    private fun activeProject(): Project? =
        IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project?.takeUnless { it.isDisposed }
            ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }

    private fun notify(project: Project, message: String, type: NotificationType) {
        group().createNotification(message, type).notify(project)
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)

    companion object {
        fun getInstance(): DeviceNotificationsService = service()
    }
}

/** Starts listening for the bridge's `command` notifications once a project is open. */
class DeviceNotificationsStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        DeviceNotificationsService.getInstance()
    }
}

/** Upstream's multi-select QuickPick: a checkbox per field (item label = key, description = filter label), grouped. */
class DeviceNotificationFieldsDialog(project: Project, private val fields: List<DeviceNotificationField>) : DialogWrapper(project, true) {
    private val boxes = LinkedHashMap<DeviceNotificationField, JBCheckBox>()

    init {
        title = "Device Notification Fields to Plot"
        setOKButtonText("Plot Selected")
        init()
    }

    /** Shows the dialog (EDT): the selected fields, or null when cancelled. */
    fun ask(): List<DeviceNotificationField>? = if (showAndGet()) boxes.filterValues { it.isSelected }.keys.toList() else null

    override fun createCenterPanel(): JComponent {
        val content = panel {
            for ((group, members) in DeviceNotificationFilter.groups(fields)) {
                group(group) {
                    for (f in members) {
                        row {
                            val box = checkBox(f.key).applyToComponent { isSelected = f.checked }.component
                            boxes[f] = box
                            comment(f.label)
                        }
                    }
                }
            }
        }
        return JBScrollPane(content).apply {
            border = JBUI.Borders.empty()
            preferredSize = JBUI.size(460, minOf(560, 80 + fields.size * 30))
        }
    }
}

/** Datalog toolbar: *Choose Device Notification Fields to Plot…* (enabled while a hub is connected). */
class ChooseDeviceNotificationFieldsAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null &&
            HubSessionService.getInstance().state.value.connection == ConnectionPhase.CONNECTED
    }

    override fun actionPerformed(e: AnActionEvent) {
        DeviceNotificationsService.getInstance().chooseFields(e.project ?: return)
    }
}

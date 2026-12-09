package dev.jbport.robothub.statusbar

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.Consumer
import dev.jbport.robothub.hub.HubLabels
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.hub.HubUiState
import dev.jbport.robothub.toolwindow.HubToolWindowFactory
import java.awt.Component
import java.awt.event.MouseEvent

class HubStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = HubStatusBarWidget.ID

    override fun getDisplayName(): String = "LEGO Hub"

    override fun createWidget(project: Project): StatusBarWidget = HubStatusBarWidget(project)
}

/** "Ruby-v1 ● connected" / "Hub: scanning…" / "Bridge: failed"; click opens the LEGO Hub tool window. */
class HubStatusBarWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    @Volatile private var current: HubUiState = HubSessionService.getInstance().state.value

    override fun ID(): String = ID

    override fun install(statusBar: StatusBar) {
        HubSessionService.getInstance().observe(this) {
            current = it
            statusBar.updateWidget(ID)
        }
    }

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun getText(): String = HubLabels.statusText(current)

    override fun getTooltipText(): String = HubLabels.statusTooltip(current)

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer {
        ToolWindowManager.getInstance(project).getToolWindow(HubToolWindowFactory.ID)?.show()
    }

    override fun dispose() {}

    companion object {
        const val ID = "dev.jbport.robothub.HubStatus"
    }
}

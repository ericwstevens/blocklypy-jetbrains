package dev.jbport.robothub.toolwindow

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import javax.swing.SwingConstants

/** Phase 0 placeholder: an empty "LEGO Hub" tool window. The device tree arrives in Phase 2. */
class HubToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val label = JBLabel("No hubs yet", SwingConstants.CENTER).apply { border = JBUI.Borders.empty(8) }
        val content = ContentFactory.getInstance().createContent(label, "", false)
        toolWindow.contentManager.addContent(content)
    }
}

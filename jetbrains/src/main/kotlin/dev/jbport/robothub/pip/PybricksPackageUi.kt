package dev.jbport.robothub.pip

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import java.util.function.Function
import javax.swing.JComponent

/** Tools menu and LEGO Hub toolbar: upstream *Install or upgrade Pybricks package*. */
class InstallPybricksPackageAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PybricksPackageService.getInstance(project).installOrUpgrade(e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

/**
 * Banner for Python files that import `pybricks` while the project interpreter lacks the package (needed for
 * code completion). Never runs Python here: the status comes from [PybricksStatusCache]; a missing or stale entry
 * starts a background check that re-evaluates the banner when it finishes.
 */
class PybricksMissingNotificationProvider : EditorNotificationProvider, DumbAware {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        if (!isPythonFile(file) || PropertiesComponent.getInstance().getBoolean(DISMISSED_KEY, false)) return null
        val text = FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence
            ?: runCatching { String(file.contentsToByteArray(), file.charset) }.getOrNull()
            ?: return null
        if (!PybricksPip.importsPybricks(text)) return null
        val sdk = PybricksPackageService.findSdk(project, file) ?: return null
        val python = PybricksPackageService.executable(sdk) ?: return null
        val cache = PybricksStatusCache.getInstance()
        cache.refreshIfStale(python) {
            ApplicationManager.getApplication().invokeLater({ EditorNotifications.getInstance(project).updateNotifications(file) }, project.disposed)
        }
        if (cache.peek(python) != PybricksStatus.Missing) return null
        val sdkName = sdk.name
        return Function { editor ->
            EditorNotificationPanel(editor, EditorNotificationPanel.Status.Warning).apply {
                text("The pybricks package isn't installed in $sdkName (needed for code completion)")
                createActionLabel("Install") { PybricksPackageService.getInstance(project).installFromBanner(file) }
                createActionLabel("Don't show again") {
                    PropertiesComponent.getInstance().setValue(DISMISSED_KEY, true)
                    EditorNotifications.getInstance(project).updateAllNotifications()
                }
            }
        }
    }

    private fun isPythonFile(file: VirtualFile): Boolean =
        !file.isDirectory && (file.fileType.name == "Python" || file.extension.equals("py", ignoreCase = true))

    companion object {
        const val DISMISSED_KEY = "dev.jbport.robothub.pybricksBannerDismissed"
    }
}

/**
 * Re-checks the package when the project's roots change (interpreter switched, packages installed through
 * PyCharm, which refreshes site-packages). PyCharm's package-management topic is `@Experimental`, so it isn't used.
 */
class PybricksRootsListener(private val project: Project) : ModuleRootListener {
    override fun rootsChanged(event: ModuleRootEvent) {
        PybricksStatusCache.getInstance().invalidateAll()
        EditorNotifications.getInstance(project).updateAllNotifications()
    }
}

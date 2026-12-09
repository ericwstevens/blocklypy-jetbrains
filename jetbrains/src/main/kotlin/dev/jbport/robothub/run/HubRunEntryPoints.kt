package dev.jbport.robothub.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.ConfigurationFromContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import dev.jbport.robothub.hub.ConnectionPhase
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.settings.HubSettings
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.ActionManager

private fun VirtualFile.isPython() = !isDirectory && isInLocalFileSystem && name.endsWith(".py", ignoreCase = true)

/** Right-click ▸ Run on a `.py` file that looks like a hub program (Pybricks/HubOS imports or a `# LEGO` header). */
class LegoHubRunConfigurationProducer : LazyRunConfigurationProducer<LegoHubRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = LegoHubRunConfigurationType.getInstance().factory

    override fun setupConfigurationFromContext(
        configuration: LegoHubRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val file = hubFile(context) ?: return false
        configuration.setFile(file)
        configuration.setGeneratedName()
        return true
    }

    override fun isConfigurationFromContext(configuration: LegoHubRunConfiguration, context: ConfigurationContext): Boolean {
        val file = contextFile(context) ?: return false
        return configuration.resolvedFile() == file.toNioPath()
    }

    /** For hub programs, rank above the regular Python configuration (both stay available). */
    override fun isPreferredConfiguration(self: ConfigurationFromContext, other: ConfigurationFromContext): Boolean =
        other.configuration !is LegoHubRunConfiguration

    private fun contextFile(context: ConfigurationContext): VirtualFile? =
        (context.location?.virtualFile ?: context.psiLocation?.containingFile?.virtualFile)?.takeIf { it.isPython() }

    private fun hubFile(context: ConfigurationContext): VirtualFile? {
        val file = contextFile(context) ?: return null
        val text = FileDocumentManager.getInstance().getDocument(file)?.charsSequence ?: return null
        return file.takeIf { HubProgramDetector.looksLikeHubProgram(text) }
    }
}

/** Runs the active editor's `.py` file on the hub with a reused or temporary LEGO Hub run configuration. */
class RunCurrentFileOnHubAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabled = project != null && targetFile(e, project) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = targetFile(e, project) ?: return
        LegoHubRunService.runFile(project, file)
    }

    private fun targetFile(e: AnActionEvent, project: Project): VirtualFile? =
        (e.getData(CommonDataKeys.EDITOR)?.virtualFile
            ?: FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
            ?: e.getData(CommonDataKeys.VIRTUAL_FILE))?.takeIf { it.isPython() }
}

/**
 * Autostart on save: a `.py` file in the active editor whose header has `# LEGO … autostart` runs
 * on the connected hub when saved (upstream `onActiveEditorSaveCallback`).
 */
/**
 * Tracks whether a save is happening because the user explicitly asked for it (⌘S / Ctrl+S,
 * File ▸ Save All). IntelliJ also auto-saves on frame deactivation and other triggers; those
 * must not start a `# LEGO autostart` program on the hub.
 */
class ExplicitSaveTracker : AnActionListener {
    override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
        if (ActionManager.getInstance().getId(action) in EXPLICIT_SAVE_ACTION_IDS) inExplicitSave = true
    }

    override fun afterActionPerformed(action: AnAction, event: AnActionEvent, result: AnActionResult) {
        if (ActionManager.getInstance().getId(action) in EXPLICIT_SAVE_ACTION_IDS) inExplicitSave = false
    }

    companion object {
        val EXPLICIT_SAVE_ACTION_IDS = setOf("SaveAll", "SaveDocument")

        /** True only while an explicit save action runs (saves happen synchronously inside it, on the EDT). */
        @Volatile
        var inExplicitSave: Boolean = false
            private set
    }
}

class HubAutostartListener : FileDocumentManagerListener {
    override fun beforeDocumentSaving(document: Document) {
        if (!HubSettings.getInstance().snapshot().autostartOnSave) return
        if (!ExplicitSaveTracker.inExplicitSave) return
        if (HubSessionService.getInstance().state.value.connection != ConnectionPhase.CONNECTED) return
        val file = FileDocumentManager.getInstance().getFile(document)?.takeIf { it.isPython() } ?: return
        if (MagicHeader.find(document.charsSequence)?.autostart != true) return
        val project = ProjectManager.getInstance().openProjects.firstOrNull { p ->
            !p.isDisposed && FileEditorManager.getInstance(p).selectedFiles.contains(file)
        } ?: return
        LegoHubRunService.getInstance(project).autostart(file)
    }
}

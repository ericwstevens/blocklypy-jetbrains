package dev.jbport.robothub.templates

import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import com.jetbrains.python.PythonFileType
import dev.jbport.robothub.pip.PybricksPackageService

/**
 * Hub types of upstream `src/pybricks/autodetect/const.ts` `HubTypeDescriptors`, with the menu text of
 * *New ▸ Pybricks File*. Each has an internal file template `fileTemplates/internal/Pybricks <hubType>.py.ft`
 * (editable under Settings ▸ Editor ▸ File and Code Templates ▸ Other).
 */
enum class PybricksHub(val hubType: String, val label: String, val menuText: String) {
    PRIME("PrimeHub", "SPIKE Prime Hub", "SPIKE Prime"),
    ESSENTIAL("EssentialHub", "SPIKE Essential Hub", "SPIKE Essential"),
    INVENTOR("InventorHub", "MINDSTORMS Robot Inventor Hub", "Robot Inventor"),
    CITY("CityHub", "City Hub", "City Hub"),
    TECHNIC("TechnicHub", "Technic Hub", "Technic Hub"),
    MOVE("MoveHub", "Move Hub", "Move Hub"),
    ;

    /** Internal file template name (registered with `<internalFileTemplate>`). */
    val templateName: String get() = "Pybricks $hubType"
}

/** *New ▸ Pybricks File* popup (plugin.xml): one action per hub type. */
class NewPybricksFileGroup : DefaultActionGroup(), DumbAware {
    init {
        PybricksHub.entries.forEach { add(NewPybricksFileAction(it)) }
    }
}

/** Asks for a file name, creates `<name>.py` from the hub's template in the selected directory and opens it. */
class NewPybricksFileAction(val hub: PybricksHub) :
    CreateFileFromTemplateAction(hub.menuText, "Create a Pybricks program for the ${hub.label}", PythonFileType.INSTANCE.icon),
    DumbAware {

    override fun buildDialog(project: Project, directory: PsiDirectory, builder: CreateFileFromTemplateDialog.Builder) {
        builder.setTitle("New Pybricks File (${hub.label})")
            .addKind(hub.menuText, PythonFileType.INSTANCE.icon, hub.templateName)
    }

    override fun getActionName(directory: PsiDirectory?, newName: String, templateName: String?): String =
        "Create Pybricks File $newName"

    override fun postProcess(createdElement: PsiFile, templateName: String?, customProperties: Map<String, String>?) {
        super.postProcess(createdElement, templateName, customProperties)
        PybricksPackageService.getInstance(createdElement.project).ensurePybricksOnce()
    }

    override fun equals(other: Any?): Boolean = other is NewPybricksFileAction && other.hub == hub
    override fun hashCode(): Int = hub.hashCode()
}

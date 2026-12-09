package dev.jbport.robothub.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.Icon
import javax.swing.JComponent

object HubIcons {
    @JvmField val Hub: Icon = IconLoader.getIcon("/icons/hub.svg", HubIcons::class.java)
}

class LegoHubRunConfigurationType : ConfigurationTypeBase(ID, "LEGO Hub", "Run a Python program on a LEGO hub", HubIcons.Hub) {
    init {
        addFactory(LegoHubConfigurationFactory(this))
    }

    val factory: ConfigurationFactory get() = configurationFactories.first()

    companion object {
        const val ID = "LegoHubRunConfiguration"

        fun getInstance(): LegoHubRunConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(LegoHubRunConfigurationType::class.java)
    }
}

class LegoHubConfigurationFactory(type: LegoHubRunConfigurationType) : ConfigurationFactory(type) {
    override fun getId(): String = LegoHubRunConfigurationType.ID

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        LegoHubRunConfiguration(project, this, "LEGO Hub")

    override fun getOptionsClass(): Class<LegoHubRunConfigurationOptions> = LegoHubRunConfigurationOptions::class.java
}

class LegoHubRunConfigurationOptions : LocatableRunConfigurationOptions() {
    /** Project-relative (`/` separators) when inside the project, else absolute. */
    var scriptPath by string("")
    /** HubOS slot 0–19; blank = from the `# LEGO slot:N` header, or ask. */
    var slot by string("")
    var autoConnect by property(true)
}

class LegoHubRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<LegoHubRunConfigurationOptions>(project, factory, name) {

    override fun getOptions(): LegoHubRunConfigurationOptions = super.getOptions() as LegoHubRunConfigurationOptions

    var scriptPath: String
        get() = options.scriptPath ?: ""
        set(value) {
            options.scriptPath = value
        }

    var slot: String
        get() = options.slot ?: ""
        set(value) {
            options.slot = value.trim()
        }

    var autoConnect: Boolean
        get() = options.autoConnect
        set(value) {
            options.autoConnect = value
        }

    fun setFile(file: VirtualFile) {
        scriptPath = RunPaths.toStored(project.basePath, file.path)
    }

    /** Absolute path of the program file, or null if not set / invalid. */
    fun resolvedFile(): Path? = RunPaths.resolve(project.basePath, scriptPath)

    /** Null when blank or invalid. */
    fun slotNumber(): Int? = slot.toIntOrNull()?.takeIf { it in SLOT_RANGE }

    override fun checkConfiguration() {
        val file = resolvedFile() ?: throw RuntimeConfigurationError("Choose the Python file to run")
        if (!Files.isRegularFile(file)) throw RuntimeConfigurationError("File not found: $file")
        if (slot.isNotBlank() && slotNumber() == null) throw RuntimeConfigurationError("Slot must be a number from 0 to 19")
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        LegoHubRunState(environment, this)

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = LegoHubRunConfigurationEditor(project)

    override fun suggestedName(): String? = resolvedFile()?.fileName?.toString()?.removeSuffix(".py")

    companion object {
        val SLOT_RANGE = 0..19
    }
}

/** Stores program paths relative to the project directory so run configurations can be shared. */
object RunPaths {
    fun toStored(basePath: String?, absolute: String): String {
        val abs = absolute.replace('\\', '/')
        val base = basePath?.replace('\\', '/')?.trimEnd('/') ?: return abs
        return if (abs.startsWith("$base/")) abs.removePrefix("$base/") else abs
    }

    fun resolve(basePath: String?, stored: String): Path? {
        if (stored.isBlank()) return null
        return try {
            val p = Path.of(stored)
            when {
                p.isAbsolute -> p.normalize()
                basePath != null -> Path.of(basePath).resolve(p).normalize()
                else -> null
            }
        } catch (_: InvalidPathException) {
            null
        }
    }
}

class LegoHubRunConfigurationEditor(private val project: Project) : SettingsEditor<LegoHubRunConfiguration>() {
    private val fileField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile().withExtensionFilter("py").withTitle("Select Python Program"),
        )
    }
    private val slotField = JBTextField(4)
    private val autoConnectBox = JBCheckBox("Connect to the last hub automatically if no hub is connected")

    private val component: JComponent = panel {
        row("Python file:") {
            cell(fileField).align(AlignX.FILL)
        }
        row("Slot:") {
            cell(slotField).comment("HubOS only, 0–19. Blank = from the <code># LEGO slot:N</code> header, or ask.")
        }
        row {
            cell(autoConnectBox)
        }
    }

    override fun resetEditorFrom(configuration: LegoHubRunConfiguration) {
        fileField.text = configuration.resolvedFile()?.toString() ?: configuration.scriptPath
        slotField.text = configuration.slot
        autoConnectBox.isSelected = configuration.autoConnect
    }

    override fun applyEditorTo(configuration: LegoHubRunConfiguration) {
        val text = fileField.text.trim()
        configuration.scriptPath = if (text.isEmpty()) "" else RunPaths.toStored(project.basePath, text)
        configuration.slot = slotField.text
        configuration.autoConnect = autoConnectBox.isSelected
    }

    override fun createEditor(): JComponent = component
}

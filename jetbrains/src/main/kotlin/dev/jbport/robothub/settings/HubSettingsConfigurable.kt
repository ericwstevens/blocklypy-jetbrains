package dev.jbport.robothub.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import dev.jbport.robothub.bridge.BridgeService

/** `Settings ▸ Tools ▸ LEGO Hub`. */
class HubSettingsConfigurable : BoundSearchableConfigurable("LEGO Hub", "dev.jbport.robothub.settings") {
    private var pending = HubSettings.getInstance().snapshot()

    override fun createPanel(): DialogPanel = panel {
        group("Bridge") {
            row("Node.js:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle("Select Node.js Executable"), null)
                    .bindText({ pending.nodePath }, { pending.nodePath = it.trim() })
                    .align(AlignX.FILL)
                    .comment("Blank = auto-detect (PATH, nvm, Homebrew, Volta). Node.js 22 or newer.")
            }
            row("bridge.js:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle("Select bridge.js"), null)
                    .bindText({ pending.bridgePath }, { pending.bridgePath = it.trim() })
                    .align(AlignX.FILL)
                    .comment("Blank = default. Changing either path restarts the bridge.")
            }
        }
        group("Hub Connection") {
            row {
                checkBox("Automatically connect to the last connected hub")
                    .bindSelected({ pending.autoConnectLastDevice }, { pending.autoConnectLastDevice = it })
            }
            row("Connection timeout (s):") {
                intTextField(1..600).bindIntText({ pending.connectionTimeoutSec }, { pending.connectionTimeoutSec = it })
            }
            row("Device visibility timeout (s):") {
                intTextField(1..600).bindIntText({ pending.deviceVisibilityTimeoutSec }, { pending.deviceVisibilityTimeoutSec = it })
                    .comment("A hub not seen while scanning for this long is removed from the list.")
            }
            row("Idle disconnect timeout (s):") {
                intTextField(0..86_400).bindIntText({ pending.idleDisconnectTimeoutSec }, { pending.idleDisconnectTimeoutSec = it })
                    .comment("0 = never disconnect an idle hub.")
            }
        }
        group("Running Programs") {
            row {
                checkBox("Run on save when the file header contains '# LEGO autostart'")
                    .bindSelected({ pending.autostartOnSave }, { pending.autostartOnSave = it })
                    .comment("Example first line: <code># LEGO slot:0 autostart</code>. Only while a hub is connected.")
            }
        }
    }

    override fun reset() {
        pending = HubSettings.getInstance().snapshot()
        super.reset()
    }

    override fun apply() {
        super.apply()
        val settings = HubSettings.getInstance()
        val old = settings.snapshot()
        val new = pending.copy(lastDeviceId = old.lastDeviceId)
        settings.update(new)
        BridgeService.getInstance().onSettingsChanged(old, new)
    }
}

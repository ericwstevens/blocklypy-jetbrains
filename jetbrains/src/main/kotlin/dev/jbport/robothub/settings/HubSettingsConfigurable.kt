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
                    .comment("Blank = auto-detect the first Node.js 22 or newer (PATH, nvm, Homebrew, Volta).")
            }
            row("bridge.js:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle("Select bridge.js"), null)
                    .bindText({ pending.bridgePath }, { pending.bridgePath = it.trim() })
                    .align(AlignX.FILL)
                    .comment("Blank = bundled bridge. Changing either path restarts the bridge.")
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
        collapsibleGroup("Advanced (HubOS / Device Notifications)") {
            row {
                checkBox("Log device notifications")
                    .bindSelected({ pending.logDeviceNotification }, { pending.logDeviceNotification = it })
                    .comment("Writes the hub's device state notifications (HubOS protocol) to the debug log.")
            }
            row {
                checkBox("Plot device notifications")
                    .bindSelected({ pending.plotDeviceNotification }, { pending.plotDeviceNotification = it })
                    .comment("Plots the chosen device notification values in the Datalog tab.")
            }
            row {
                checkBox("Log tunnel notifications")
                    .bindSelected({ pending.logTunnelNotification }, { pending.logTunnelNotification = it })
                    .comment("Writes HubOS tunnel messages to the debug log.")
            }
            row("Plot filter:") {
                textField()
                    .bindText({ pending.deviceNotificationPlotFilter }, { pending.deviceNotificationPlotFilter = it.trim() })
                    .align(AlignX.FILL)
                    .comment("Comma-separated values to plot, e.g. <code>ImuValues.yaw, Motor[A].speed</code>. " +
                        "Easier: <i>Choose Device Notification Fields to Plot…</i> in the Datalog toolbar while a hub is connected.")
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

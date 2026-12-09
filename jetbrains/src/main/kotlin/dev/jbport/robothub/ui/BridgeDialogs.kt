package dev.jbport.robothub.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.swing.JList

data class QuickPickItem(val label: String, val description: String? = null, val detail: String? = null)

/**
 * IDE side of the bridge's `ui.*` requests (docs/rpc-protocol.md §7). Each call suspends the caller
 * (never the RPC reader thread) until the user answers on the EDT.
 */
object BridgeDialogs {
    private const val TITLE = "LEGO Hub"

    /** `ui.message` with buttons: returns the chosen item or null if dismissed. */
    suspend fun message(level: String, message: String, items: List<String>, modal: Boolean): String? =
        withContext(Dispatchers.EDT) {
            val icon = when (level) {
                "error" -> Messages.getErrorIcon()
                "warn" -> Messages.getWarningIcon()
                else -> Messages.getInformationIcon()
            }
            // VS Code adds an implicit Cancel to modal messages; Esc / close returns -1 here.
            val options = if (modal) (items + "Cancel").toTypedArray() else items.toTypedArray()
            val index = Messages.showDialog(activeProject(), message, TITLE, options, 0, icon)
            items.getOrNull(index)
        }

    /** `ui.quickPick`: a chooser popup; returns the item index or null if cancelled. */
    suspend fun quickPick(title: String?, placeHolder: String?, items: List<QuickPickItem>): Int? {
        if (items.isEmpty()) return null
        val result = CompletableDeferred<Int?>()
        withContext(Dispatchers.EDT) {
            val indexed = items.withIndex().toList()
            val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(indexed)
                .setTitle(title ?: placeHolder ?: TITLE)
                .setRenderer(object : ColoredListCellRenderer<IndexedValue<QuickPickItem>>() {
                    override fun customizeCellRenderer(
                        list: JList<out IndexedValue<QuickPickItem>>,
                        value: IndexedValue<QuickPickItem>?,
                        index: Int,
                        selected: Boolean,
                        hasFocus: Boolean,
                    ) {
                        val item = value?.value ?: return
                        append(item.label)
                        item.description?.takeIf { it.isNotBlank() }?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                        item.detail?.takeIf { it.isNotBlank() }?.let { toolTipText = it }
                    }
                })
                .setItemChosenCallback { result.complete(it.index) }
                .addListener(object : JBPopupListener {
                    override fun onClosed(event: LightweightWindowEvent) {
                        // On OK the chosen callback completes the result (it may run after this).
                        if (!event.isOk) result.complete(null)
                    }
                })
                .createPopup()
            val project = activeProject()
            if (project != null) popup.showCenteredInCurrentWindow(project) else popup.showInFocusCenter()
        }
        return result.await()
    }

    /** `ui.inputBox`: returns the entered text or null if cancelled. */
    suspend fun inputBox(title: String?, prompt: String?, value: String?, placeHolder: String?, password: Boolean): String? =
        withContext(Dispatchers.EDT) {
            val message = prompt ?: placeHolder ?: ""
            if (password) Messages.showPasswordDialog(activeProject(), message, title ?: TITLE, null)
            else Messages.showInputDialog(activeProject(), message, title ?: TITLE, null, value ?: "", null)
        }

    private fun activeProject(): Project? =
        IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project
            ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }
}

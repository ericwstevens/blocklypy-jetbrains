package dev.jbport.robothub.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import dev.jbport.robothub.hub.HubSessionService
import dev.jbport.robothub.run.LegoHubRunConfiguration
import dev.jbport.robothub.toolwindow.HubPanel

private val slotSession get() = HubSessionService.getInstance()

/** Base for HubOS slot actions: enabled only while a HubOS hub is connected. */
abstract class SlotAction(private val needsSelection: Boolean) : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val s = slotSession.state.value
        val selected = e.getData(HubPanel.SELECTED_SLOT)
        // Unknown slots (used = false) may still hold a program the bridge did not upload, so allow them too.
        e.presentation.isEnabled = s.isHubOs && (!needsSelection || selected != null)
    }
}

class RefreshSlotsAction : SlotAction(false) {
    override fun actionPerformed(e: AnActionEvent) {
        slotSession.refreshSlots()
    }
}

class MoveSlotAction : SlotAction(true) {
    override fun actionPerformed(e: AnActionEvent) {
        val from = e.getData(HubPanel.SELECTED_SLOT) ?: return
        val used = slotSession.state.value.slots.orEmpty().filter { it.used }.map { it.slot }.toSet()
        val range = LegoHubRunConfiguration.SLOT_RANGE
        val validator = object : InputValidator {
            override fun checkInput(input: String?): Boolean = input?.trim()?.toIntOrNull()?.let { it in range && it != from.slot } == true
            override fun canClose(input: String?): Boolean = checkInput(input)
        }
        val input = Messages.showInputDialog(
            e.project, "Move slot ${from.slot}${from.name?.let { " ($it)" } ?: ""} to slot (${range.first}–${range.last}):",
            "Move Slot", null, "", validator,
        ) ?: return
        val to = input.trim().toInt()
        if (to in used && Messages.showYesNoDialog(
                e.project, "Slot $to already holds a program. Replace it?", "Move Slot", Messages.getWarningIcon(),
            ) != Messages.YES
        ) return
        slotSession.moveSlot(from.slot, to)
    }
}

class ClearSlotAction : SlotAction(true) {
    override fun actionPerformed(e: AnActionEvent) {
        val slot = e.getData(HubPanel.SELECTED_SLOT) ?: return
        val answer = Messages.showYesNoDialog(
            e.project, "Delete the program in slot ${slot.slot}${slot.name?.let { " ($it)" } ?: ""}?", "Clear Slot",
            Messages.getWarningIcon(),
        )
        if (answer == Messages.YES) slotSession.clearSlot(slot.slot)
    }
}

class ClearAllSlotsAction : SlotAction(false) {
    override fun actionPerformed(e: AnActionEvent) {
        val answer = Messages.showYesNoDialog(
            e.project, "Delete the programs in all slots of the hub?", "Clear All Slots", Messages.getWarningIcon(),
        )
        if (answer == Messages.YES) slotSession.clearSlot(null)
    }
}

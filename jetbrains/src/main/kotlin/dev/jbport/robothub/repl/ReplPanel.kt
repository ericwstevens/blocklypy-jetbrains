package dev.jbport.robothub.repl

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.ActivityTracker
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JPanel

/** The "REPL" tab of the LEGO Hub tool window: hub REPL output plus a single-line input with history. */
class ReplPanel(project: Project) : SimpleToolWindowPanel(true, true), Disposable {
    private val repl = HubReplService.getInstance(project)
    private val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project)
        .apply { setViewer(true) }.console
    private val input = JBTextField()
    private val history = InputHistory(HISTORY_SIZE)
    val preferredFocus get() = input

    init {
        Disposer.register(this, console)
        val group = ActionManager.getInstance().getAction(TOOLBAR_GROUP) as ActionGroup
        val toolbar = ActionManager.getInstance().createActionToolbar("RobotHubRepl", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        input.emptyText.text = "Open the REPL to type Python (Enter sends, ↑/↓ history, Ctrl+C interrupts)"
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) = onKey(e)
        })
        setContent(JPanel(BorderLayout()).apply {
            add(console.component, BorderLayout.CENTER)
            add(input, BorderLayout.SOUTH)
            input.border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBUI.CurrentTheme.ToolWindow.borderColor()), input.border)
        })

        repl.attach(this, object : HubReplService.Sink {
            override fun print(text: String, kind: HubReplService.Kind) = console.print(text, contentType(kind))
            override fun clear() = console.clear()
        })
        var wasOpen = false
        repl.observe(this) { s ->
            input.isEnabled = s.canType
            if (s.canType && !wasOpen && isShowing) input.requestFocusInWindow()
            wasOpen = s.canType
            ActivityTracker.getInstance().inc() // refresh toolbar enablement
        }
    }

    private fun onKey(e: KeyEvent) {
        val ctrl = e.isControlDown && !e.isShiftDown && !e.isAltDown && !e.isMetaDown
        when {
            e.keyCode == KeyEvent.VK_ENTER -> {
                val line = input.text
                history.add(line)
                input.text = ""
                repl.send(line)
            }
            e.keyCode == KeyEvent.VK_UP -> history.previous(input.text)?.let { input.text = it }
            e.keyCode == KeyEvent.VK_DOWN -> history.next()?.let { input.text = it }
            // Ctrl+C copies when text is selected (Windows/Linux); otherwise it interrupts.
            ctrl && e.keyCode == KeyEvent.VK_C && input.selectedText.isNullOrEmpty() -> repl.interrupt()
            ctrl && e.keyCode == KeyEvent.VK_D -> repl.endOfInput()
            else -> return
        }
        e.consume()
    }

    private fun contentType(kind: HubReplService.Kind) = when (kind) {
        HubReplService.Kind.OUTPUT -> ConsoleViewContentType.NORMAL_OUTPUT
        HubReplService.Kind.ERROR -> ConsoleViewContentType.ERROR_OUTPUT
        HubReplService.Kind.INPUT -> ConsoleViewContentType.USER_INPUT
        HubReplService.Kind.SYSTEM -> ConsoleViewContentType.SYSTEM_OUTPUT
    }

    override fun dispose() {}

    companion object {
        const val TOOLBAR_GROUP = "dev.jbport.robothub.ReplToolbar"
        private const val HISTORY_SIZE = 100
    }
}

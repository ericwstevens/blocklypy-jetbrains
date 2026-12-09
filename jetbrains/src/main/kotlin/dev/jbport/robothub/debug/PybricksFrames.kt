package dev.jbport.robothub.debug

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.LocalTimeCounter
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProviderBase
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueModifier
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.jetbrains.python.PythonFileType
import java.nio.file.Path

/** Assigns a new value to a top-level local of a stopped frame (`debug.setVariable`). */
fun interface VariableSetter {
    fun set(frame: PybricksStackFrame, name: String, value: String, callback: XValueModifier.XModificationCallback)
}

/** A stop on the hub: one execution stack with one frame. */
class PybricksSuspendContext(val frame: PybricksStackFrame) : XSuspendContext() {
    private val stack = PybricksExecutionStack(frame)

    override fun getActiveExecutionStack(): XExecutionStack = stack

    override fun getExecutionStacks(): Array<XExecutionStack> = arrayOf(stack)
}

class PybricksExecutionStack(private val frame: PybricksStackFrame) : XExecutionStack("Hub program") {
    override fun getTopFrame(): XStackFrame = frame

    /** The hub reports only the current frame (the top frame, index 0). */
    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        container.addStackFrames(if (firstFrameIndex <= 0) listOf(frame) else emptyList(), true)
    }
}

/** The hub program at [file]:[line] (1-based) with the snapshot of its locals. */
class PybricksStackFrame(
    val file: Path,
    val line: Int,
    private val position: XSourcePosition?,
    variables: List<DebugVariable>,
    private val setter: VariableSetter?,
) : XStackFrame() {
    /** The latest snapshot; [update] replaces a variable after `setVariable`. */
    @Volatile var variables: List<DebugVariable> = variables
        private set

    override fun getSourcePosition(): XSourcePosition? = position

    override fun getEqualityObject(): Any = file

    override fun customizePresentation(component: ColoredTextContainer) {
        component.append("${file.fileName}:$line", SimpleTextAttributes.REGULAR_ATTRIBUTES)
        component.append(" (on the hub)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        component.setIcon(AllIcons.Debugger.Frame)
    }

    override fun computeChildren(node: XCompositeNode) {
        node.addChildren(PybricksValues.children(variables) { v -> setter?.let { PybricksValueModifier(this, v, it) } }, true)
    }

    fun update(variable: DebugVariable) {
        variables = variables.map { if (it.name == variable.name) variable else it }.let { list ->
            if (list.any { it.name == variable.name }) list else list + variable
        }
    }
}

/** One entry of the variables snapshot; containers the hub expanded have children (read-only). */
class PybricksValue(val variable: DebugVariable, private val modifier: XValueModifier?) : XNamedValue(variable.name) {
    override fun computePresentation(node: XValueNode, place: XValuePlace) {
        node.setPresentation(PybricksValues.icon(variable), variable.type.ifEmpty { null }, variable.value, variable.hasChildren)
    }

    override fun computeChildren(node: XCompositeNode) {
        node.addChildren(PybricksValues.children(variable.children) { null }, true)
    }

    override fun getModifier(): XValueModifier? = modifier
}

class PybricksValueModifier(
    private val frame: PybricksStackFrame,
    private val variable: DebugVariable,
    private val setter: VariableSetter,
) : XValueModifier() {
    override fun setValue(expression: XExpression, callback: XModificationCallback) {
        setter.set(frame, variable.name, expression.expression, callback)
    }

    override fun calculateInitialValueEditorText(callback: XInitialValueCallback) {
        callback.setValue(variable.value)
    }
}

object PybricksValues {
    /** [modifier] gives the modifier for a top-level variable (null = read-only). */
    fun children(variables: List<DebugVariable>, modifier: (DebugVariable) -> XValueModifier?): XValueChildrenList {
        val list = XValueChildrenList(variables.size)
        variables.forEach { list.add(PybricksValue(it, modifier(it))) }
        return list
    }

    fun icon(v: DebugVariable) = if (v.hasChildren) AllIcons.Debugger.Db_array else AllIcons.Debugger.Db_primitive
}

/** Python highlighting for "Set Value"; no expression evaluation (the hub cannot evaluate). */
object PybricksEditorsProvider : XDebuggerEditorsProviderBase() {
    override fun getFileType(): FileType = PythonFileType.INSTANCE

    override fun createExpressionCodeFragment(project: Project, text: String, context: PsiElement?, isPhysical: Boolean): PsiFile =
        PsiFileFactory.getInstance(project)
            .createFileFromText("hub-value.py", PythonFileType.INSTANCE, text, LocalTimeCounter.currentTime(), true)
}

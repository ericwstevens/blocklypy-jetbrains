package dev.jbport.robothub.debug

import com.intellij.execution.RunManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import dev.jbport.robothub.run.HubProgramDetector
import dev.jbport.robothub.run.LegoHubRunConfiguration
import dev.jbport.robothub.run.LegoHubRunConfigurationType
import java.nio.file.Path

/**
 * Line breakpoints for programs debugged on a LEGO hub. Python's own line breakpoint type is internal API in
 * 2026.3, so hub sources get this type instead: its higher [getPriority] makes a gutter click in a hub source
 * create it, while other `.py` files keep Python breakpoints. No conditions or log expressions (the hub cannot
 * evaluate); which lines can really stop is known only after compiling (`breakpointLines`).
 */
class PybricksLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>(ID, "LEGO Hub Line Breakpoints") {
    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null

    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        if (!HubSources.isPython(file)) return false
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return false
        return HubSources.mayHaveCode(document, line) && HubSources.isHubSource(project, file, document)
    }

    override fun getPriority(): Int = PRIORITY

    companion object {
        const val ID = "lego-hub-line"
        /** Above Python's line breakpoints (0). */
        const val PRIORITY = 100
    }
}

/** Which Python files belong to hub programs (for [PybricksLineBreakpointType]). */
object HubSources {
    fun isPython(file: VirtualFile) = !file.isDirectory && file.isInLocalFileSystem && file.name.endsWith(".py", ignoreCase = true)

    /**
     * A hub program (Pybricks/HubOS imports or a `# LEGO` header), or any file under the folder of a LEGO Hub run
     * configuration's program: the hub names imported project modules relative to that folder.
     */
    fun isHubSource(project: Project, file: VirtualFile, document: Document): Boolean {
        if (HubProgramDetector.looksLikeHubProgram(document.charsSequence)) return true
        val path = runCatching { file.toNioPath() }.getOrNull() ?: return false
        val folders = RunManager.getInstance(project).getConfigurationsList(LegoHubRunConfigurationType.getInstance())
            .mapNotNull { (it as? LegoHubRunConfiguration)?.resolvedFile()?.parent }
        return isUnderAny(path, folders)
    }

    fun isUnderAny(path: Path, folders: Collection<Path>): Boolean = folders.any { path.normalize().startsWith(it.normalize()) }

    /** Not blank and not only a comment; whether the hub can stop there is decided after compiling. */
    fun mayHaveCode(document: Document, line: Int): Boolean {
        if (line < 0 || line >= document.lineCount) return false
        val text = document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))
        return mayHaveCode(text)
    }

    fun mayHaveCode(lineText: CharSequence): Boolean {
        val t = lineText.trim()
        return t.isNotEmpty() && !t.startsWith("#")
    }
}

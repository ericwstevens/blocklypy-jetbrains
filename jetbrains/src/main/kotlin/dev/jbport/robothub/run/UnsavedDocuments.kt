package dev.jbport.robothub.run

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import dev.jbport.robothub.bridge.DocumentText
import java.nio.file.Path

/** The `documents` parameter of `compileAndRun` / `analyzeImports` (docs/rpc-protocol.md). */
object UnsavedDocuments {
    /**
     * Every unsaved `.py` buffer in the project content, plus the one for [file] even if it is outside the
     * content. They shadow disk content for the program and its imports. Call inside a read action.
     */
    fun python(project: Project, file: Path?): List<DocumentText> {
        val fdm = FileDocumentManager.getInstance()
        val index = ProjectFileIndex.getInstance(project)
        return fdm.unsavedDocuments.mapNotNull { doc ->
            val vf = fdm.getFile(doc) ?: return@mapNotNull null
            if (!vf.isInLocalFileSystem || !vf.name.endsWith(".py", ignoreCase = true)) return@mapNotNull null
            val path = vf.toNioPath()
            if (!index.isInContent(vf) && path != file) return@mapNotNull null
            DocumentText(path.toString(), doc.text)
        }
    }
}

package dev.jbport.robothub.run

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Files
import java.nio.file.Path

/** Turns `File "<name>", line N` in hub tracebacks into links to the local project file. */
class HubTracebackFilter(private val project: Project, private val runFile: Path) : Filter, DumbAware {
    private val roots: List<Path> by lazy {
        runReadActionBlocking {
            ProjectRootManager.getInstance(project).contentRoots.mapNotNull { runCatching { it.toNioPath() }.getOrNull() }
        }
    }

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val frame = TracebackLinks.parse(line) ?: return null
        val path = TracebackLinks.resolve(frame.name, runFile, roots) { Files.isRegularFile(it) } ?: return null
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return null
        val offset = entireLength - line.length
        return Filter.Result(offset + frame.start, offset + frame.end, OpenFileHyperlinkInfo(project, vf, (frame.line - 1).coerceAtLeast(0)))
    }
}

/** Links "LEGO Hub tool window" in run-console messages to the tool window. */
class OpenHubToolWindowFilter(private val project: Project) : Filter, DumbAware {
    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val i = line.indexOf(LINK_TEXT)
        if (i < 0) return null
        val offset = entireLength - line.length
        return Filter.Result(offset + i, offset + i + LINK_TEXT.length, HyperlinkInfo { LegoHubRunService.openHubToolWindow(it) })
    }

    companion object {
        const val LINK_TEXT = "LEGO Hub tool window"
    }
}

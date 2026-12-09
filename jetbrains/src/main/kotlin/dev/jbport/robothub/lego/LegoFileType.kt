package dev.jbport.robothub.lego

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon

/**
 * LEGO robotics project files (SPIKE / Robot Inventor / EV3 / EV3 Classroom / WeDo 2.0), all read by
 * blocklypy through the bridge's `convert`. Binary (zip or LEGO binary formats), so never opened as text.
 */
object LegoProjectFileType : FileType {
    /** Every extension upstream's viewer registers (package.json `customEditors`), lower case. */
    val EXTENSIONS = listOf("llsp3", "llsp", "lms", "lmsp", "ev3", "ev3m", "rbf", "proj")

    val ICON: Icon by lazy { IconLoader.getIcon("/icons/legoFile.svg", LegoProjectFileType::class.java) }

    override fun getName() = "LEGO Project"
    override fun getDescription() = "LEGO robotics project (SPIKE, Robot Inventor, EV3, WeDo)"
    override fun getDisplayName() = "LEGO Project"
    override fun getDefaultExtension() = "llsp3"
    override fun getIcon(): Icon = ICON
    override fun isBinary() = true
    override fun isReadOnly() = true

    /** By extension, so it also works when another plugin claims one of them (e.g. `.proj`). */
    fun isLegoFile(file: VirtualFile?): Boolean =
        file != null && !file.isDirectory && file.extension?.lowercase() in EXTENSIONS
}

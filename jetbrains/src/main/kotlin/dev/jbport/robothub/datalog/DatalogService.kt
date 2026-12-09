package dev.jbport.robothub.datalog

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.RpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Datalog commands of one project (Clear, Export CSV) and the `datalogFile` balloons for the exports it started.
 * The chart itself lives in [DatalogPanel].
 */
@Service(Service.Level.PROJECT)
class DatalogService(private val project: Project, val cs: CoroutineScope) {
    /** Folders this project exported to: `datalogFile` events for other folders belong to another project. */
    private val exportFolders = ConcurrentHashMap.newKeySet<String>()

    init {
        cs.launch { BridgeService.getInstance().events.collect { if (it is BridgeEvent.DatalogFile) onDatalogFile(it) } }
    }

    /** Upstream *Clear datalog*; the chart resets through the bridge's `plot start` notification. */
    fun clear() {
        cs.launch(Dispatchers.IO) {
            try {
                BridgeService.getInstance().api().plotClear()
            } catch (e: RpcException) {
                notify("Could not clear the datalog: ${e.message}", NotificationType.ERROR)
            }
        }
    }

    /** Asks for a folder (default: project root), then `plot.export`. Call on the EDT. */
    fun exportCsv() {
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
            .withTitle("Export Datalog CSV")
            .withDescription("Folder for datalog-<date>-<time>.csv")
        val folder = FileChooser.chooseFile(descriptor, project, project.guessProjectDir()) ?: return
        val path = folder.toNioPath().toString()
        exportFolders += normalize(path)
        cs.launch(Dispatchers.IO) {
            try {
                if (BridgeService.getInstance().api().plotExport(path) == null) {
                    notify("No plot data available.", NotificationType.INFORMATION)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                notify("Could not export the datalog: ${e.message}", NotificationType.ERROR)
            }
        }
    }

    private suspend fun onDatalogFile(e: BridgeEvent.DatalogFile) {
        val parent = File(e.path).parent ?: return
        if (normalize(parent) !in exportFolders) return
        val name = File(e.path).name
        if (e.streaming) {
            notify("Recording datalog to $name: new rows are appended until the program ends.", NotificationType.INFORMATION)
            return
        }
        // Appending stopped: refresh so an open editor shows every row.
        val file = withContext(Dispatchers.IO) {
            LocalFileSystem.getInstance().refreshAndFindFileByPath(e.path)?.also { VfsUtil.markDirtyAndRefresh(false, false, false, it) }
        }
        val rows = e.rows?.let { " ($it rows)" } ?: ""
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
            .createNotification("Datalog saved to $name$rows", NotificationType.INFORMATION)
        if (file != null) {
            notification.addAction(NotificationAction.createSimpleExpiring("Open CSV") { open(file) })
        }
        withContext(Dispatchers.EDT) { notification.notify(project) }
    }

    private fun open(file: VirtualFile) {
        if (!project.isDisposed && file.isValid) OpenFileDescriptor(project, file).navigate(true)
    }

    private fun notify(message: String, type: NotificationType) {
        thisLogger().info("Datalog: $message")
        NotificationGroupManager.getInstance().getNotificationGroup(BridgeService.NOTIFICATION_GROUP)
            .createNotification(message, type).notify(project)
    }

    /** Lexical only (no file-system access on the EDT); the bridge joins the folder we sent with the file name. */
    private fun normalize(path: String): String = File(path).absoluteFile.normalize().path

    companion object {
        fun getInstance(project: Project): DatalogService = project.service()
    }
}

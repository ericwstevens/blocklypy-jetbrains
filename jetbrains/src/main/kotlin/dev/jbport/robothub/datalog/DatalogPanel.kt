package dev.jbport.robothub.datalog

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.BridgeService
import dev.jbport.robothub.bridge.BridgeState
import dev.jbport.robothub.bridge.RpcException
import dev.jbport.robothub.webview.WebviewPage
import dev.jbport.robothub.webview.WebviewPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * The "Datalog" tab of the LEGO Hub tool window (upstream `DatalogView`). The JCEF page is created by [activate]
 * (first time the tab is selected) and disposed with the tab. On every page load it gets the current plot
 * (`plot.get` → `setHeaders` with the rows); afterwards `plot` notifications are forwarded 1:1 ([PlotMessages]).
 */
class DatalogPanel(private val project: Project) : SimpleToolWindowPanel(true, true), UiDataProvider, Disposable {
    private var webview: WebviewPanel? = null
    /** > 0 while a `plot.get` is in flight: notifications that arrive meanwhile are already in its snapshot. */
    private val refreshing = AtomicInteger()

    init {
        val group = ActionManager.getInstance().getAction(TOOLBAR_GROUP) as ActionGroup
        val toolbar = ActionManager.getInstance().createActionToolbar("RobotHubDatalog", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
    }

    /** Creates the page on first call. EDT. */
    fun activate() {
        if (webview != null) return
        val page = WebviewPanel(WebviewPage.DATALOG, this)
        webview = page
        setContent(page.component)
        page.onPageReady { refresh(ChartTypeChange.KEEP) }
        BridgeService.getInstance().addListener(this) { e ->
            if (e is BridgeEvent.Plot && refreshing.get() == 0) PlotMessages.forPlotEvent(e)?.let { page.postMessageScript(it) }
        }
    }

    /** `plot.get` → `setHeaders` (upstream on resolve; with [ChartTypeChange.TOGGLE] for *Toggle chart type*). */
    fun refresh(chartType: ChartTypeChange) {
        val page = webview ?: return
        DatalogService.getInstance(project).cs.launch(Dispatchers.IO) {
            refreshing.incrementAndGet()
            try {
                val snapshot = BridgeService.getInstance().api().plotGet()
                page.postMessageScript(PlotMessages.setHeaders(snapshot, chartType))
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                thisLogger().info("Datalog: plot.get failed: $e")
            } finally {
                refreshing.decrementAndGet()
            }
        }
    }

    val isActive: Boolean get() = webview != null

    override fun uiDataSnapshot(sink: DataSink) {
        sink[KEY] = this
    }

    override fun dispose() {
        webview = null
    }

    companion object {
        const val TOOLBAR_GROUP = "dev.jbport.robothub.DatalogToolbar"
        val KEY: DataKey<DatalogPanel> = DataKey.create("dev.jbport.robothub.datalogPanel")
    }
}

private fun bridgeRunning() = BridgeService.getInstance().state.value is BridgeState.Running

/** Upstream *Clear datalog*. */
class ClearDatalogAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && bridgeRunning()
    }
    override fun actionPerformed(e: AnActionEvent) {
        DatalogService.getInstance(e.project ?: return).clear()
    }
}

/** Upstream *Toggle chart type* (IDE-only: `setHeaders` with `chartType: null` switches line/bar). */
class ToggleDatalogChartTypeAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(DatalogPanel.KEY)?.isActive == true && bridgeRunning()
    }
    override fun actionPerformed(e: AnActionEvent) {
        e.getData(DatalogPanel.KEY)?.refresh(ChartTypeChange.TOGGLE)
    }
}

/** Upstream *Open Data Log CSV*: folder chooser → `plot.export`; the `datalogFile` balloon offers *Open CSV*. */
class ExportDatalogCsvAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && bridgeRunning()
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        DatalogService.getInstance(project).exportCsv()
    }
}

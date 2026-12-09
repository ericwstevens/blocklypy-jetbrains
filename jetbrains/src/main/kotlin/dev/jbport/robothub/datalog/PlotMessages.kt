package dev.jbport.robothub.datalog

import dev.jbport.robothub.bridge.BridgeEvent
import dev.jbport.robothub.bridge.PlotSnapshot
import dev.jbport.robothub.webview.WebviewHtml
import kotlinx.serialization.json.JsonPrimitive

/** Datalog chart type for `setHeaders`: [KEEP] omits the key, [TOGGLE] sends `null` (docs/webview-messages.md §3). */
enum class ChartTypeChange { KEEP, TOGGLE, LINE, BAR }

/**
 * DatalogWebview messages as JavaScript object-literal expressions (posted with `WebviewPanel.postMessageScript`).
 *
 * Why not JSON: the bridge sends a missing value as `null` (JSON has no NaN), but the page copies rows into
 * `Float64Array`s, where `null` becomes `0` while `NaN` leaves a gap in the chart. So every number is written as a
 * JS literal and `null` as `NaN`, and the page receives a real `NaN` (upstream sends `NaN` through structured
 * clone). Strings are JSON-quoted and made script-safe.
 */
object PlotMessages {
    fun setHeaders(columns: List<String>, rows: List<List<Double?>>, chartType: ChartTypeChange = ChartTypeChange.KEEP): String =
        buildString {
            append("{\"command\":\"setHeaders\",\"cols\":[")
            columns.joinTo(this, ",") { string(it) }
            append("],\"rows\":[")
            rows.joinTo(this, ",") { row(it) }
            append(']')
            when (chartType) {
                ChartTypeChange.KEEP -> {}
                ChartTypeChange.TOGGLE -> append(",\"chartType\":null")
                ChartTypeChange.LINE -> append(",\"chartType\":\"line\"")
                ChartTypeChange.BAR -> append(",\"chartType\":\"bar\"")
            }
            append('}')
        }

    fun setHeaders(snapshot: PlotSnapshot, chartType: ChartTypeChange = ChartTypeChange.KEEP): String =
        setHeaders(snapshot.columns, snapshot.rows, chartType)

    fun addData(row: List<Double?>): String = "{\"command\":\"addData\",\"row\":${row(row)}}"

    /** The 1:1 forward of a `plot` notification (`start` → setHeaders keeping the chart type, `data` → addData). */
    fun forPlotEvent(e: BridgeEvent.Plot): String? = when (e.kind) {
        "start" -> setHeaders(e.columns ?: listOf("timestamp"), e.rows ?: emptyList())
        "data" -> e.row?.let { addData(it) }
        else -> null
    }

    internal fun row(values: List<Double?>): String = values.joinToString(",", "[", "]") { number(it) }

    internal fun number(v: Double?): String = when {
        v == null || v.isNaN() -> "NaN"
        v == Double.POSITIVE_INFINITY -> "Infinity"
        v == Double.NEGATIVE_INFINITY -> "-Infinity"
        v == Math.rint(v) && kotlin.math.abs(v) < 1e15 -> v.toLong().toString()
        else -> v.toString() // Kotlin's Double format (e.g. 1.0E-5) is a valid JS literal
    }

    private fun string(s: String): String = WebviewHtml.scriptSafeJson(JsonPrimitive(s).toString())
}

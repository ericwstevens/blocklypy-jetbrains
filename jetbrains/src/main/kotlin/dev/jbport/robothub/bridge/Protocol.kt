package dev.jbport.robothub.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Typed view of docs/rpc-protocol.md (v1). Parsing is lenient: unknown fields are ignored. */
const val PROTOCOL_VERSION = 1

data class DeviceInfo(
    val deviceId: String,
    val name: String,
    val deviceType: String,
    val os: String,
    val rssi: Int?,
    val layer: String,
) {
    companion object {
        fun parse(e: JsonElement?): DeviceInfo? {
            val o = e as? JsonObject ?: return null
            return DeviceInfo(
                deviceId = o.str("deviceId") ?: return null,
                name = o.str("name") ?: "",
                deviceType = o.str("deviceType") ?: "",
                os = o.str("os") ?: "",
                rssi = o.int("rssi"),
                layer = o.str("layer") ?: "",
            )
        }
    }
}

data class InitializeResult(val protocolVersion: Int, val bridgeVersion: String, val methods: List<String>, val layers: List<String>)
data class PingResult(val pong: Boolean, val time: Long?)
data class ScanResult(val scanning: Boolean, val devices: List<DeviceInfo>)
data class ConnectResult(val device: DeviceInfo?, val info: List<Pair<String, String>>)
data class RunResult(val deviceId: String?, val file: String?, val filename: String?, val slot: Int?, val size: Int?)
data class DocumentText(val path: String, val text: String)
data class DiagnosticInfo(val file: String, val line: Int?, val message: String)
/**
 * `convert` result (upstream `convertFileToPython`). [views] lists the non-null contents in upstream order
 * `preview, pseudo, pycode, graph`.
 */
data class ConvertResult(
    val filename: String?,
    val pycode: String?,
    val pseudo: String?,
    val preview: String?,
    val graph: String?,
    val views: List<String>,
) {
    /** Content for a view id (`preview`, `pseudo`, `pycode`, `graph`), or null when absent/empty. */
    fun content(view: String): String? = when (view) {
        "preview" -> preview
        "pseudo" -> pseudo
        "pycode" -> pycode
        "graph" -> graph
        else -> null
    }?.takeIf { it.isNotEmpty() }

    companion object {
        fun parse(e: JsonElement?): ConvertResult {
            val o = e.asObject()
            return ConvertResult(o.str("filename"), o.str("pycode"), o.str("pseudo"), o.str("preview"), o.str("graph"), o.strings("views"))
        }
    }
}

/** `analyzeImports` result: Graphviz [svg] (may be empty), DOT source and every local module (absolute paths). */
data class ImportGraph(val svg: String, val dot: String?, val modules: List<ModuleRef>)
data class ModuleRef(val name: String, val path: String)

/** `plot.get` result: column specs (`columns[0]` = "timestamp") and rows; `null` = missing value. */
data class PlotSnapshot(val columns: List<String>, val rows: List<List<Double?>>)

/** `{hubType, label}` of `autodetect` (`hubType` is the id passed to `autodetect.createTemplate`). */
data class HubTypeRef(val hubType: String, val label: String) {
    companion object {
        fun parse(e: JsonElement?): HubTypeRef? {
            val o = e as? JsonObject ?: return null
            val id = o.str("hubType") ?: return null
            return HubTypeRef(id, o.str("label") ?: id)
        }
    }
}

/**
 * `autodetect` result. [devices] stay raw (upstream `DeviceObjectType`; passed back to `autodetect.createTemplate`
 * unchanged); [sizing] is the AutoDetectWebview `initialize` payload without `command`, or null when the page is
 * not shown.
 */
data class AutodetectResult(
    val hubName: String?,
    val hubType: HubTypeRef?,
    val devices: JsonArray,
    val sizing: JsonObject?,
    val hubTypes: List<HubTypeRef>,
) {
    companion object {
        fun parse(e: JsonElement?): AutodetectResult {
            val o = e.asObject()
            return AutodetectResult(
                hubName = o.str("hubName"),
                hubType = HubTypeRef.parse(o["hubType"]),
                devices = o["devices"] as? JsonArray ?: JsonArray(emptyList()),
                sizing = o["sizing"] as? JsonObject,
                hubTypes = (o["hubTypes"] as? JsonArray)?.mapNotNull { HubTypeRef.parse(it) } ?: emptyList(),
            )
        }
    }
}

/** `autodetect.createTemplate` result: the written file ([path], null without `targetDir`) and the code. */
data class TemplateResult(val path: String?, val code: String)

/** One `deviceNotifications.fields` item (upstream QuickPick item): [group] separator, [key] label, [label] filter token. */
data class DeviceNotificationField(val group: String, val key: String, val label: String, val checked: Boolean)

/** `deviceNotifications.fields` result: the current filter and the fields of the last device-notification packet. */
data class DeviceNotificationFields(val filter: String, val fields: List<DeviceNotificationField>) {
    companion object {
        fun parse(e: JsonElement?): DeviceNotificationFields {
            val o = e.asObject()
            val fields = (o["fields"] as? JsonArray)?.mapNotNull { f ->
                val fo = f as? JsonObject ?: return@mapNotNull null
                val label = fo.str("label") ?: return@mapNotNull null
                DeviceNotificationField(fo.str("group") ?: "", fo.str("key") ?: label, label, fo.bool("checked") ?: false)
            } ?: emptyList()
            return DeviceNotificationFields(o.str("filter") ?: "", fields)
        }
    }
}

/** `DebugVariable` of the `debug.*` methods: display [value], hub [type], [children] for containers the hub expanded. */
data class DebugVariableInfo(val name: String, val value: String, val type: String, val children: List<DebugVariableInfo>) {
    companion object {
        fun parse(e: JsonElement?): DebugVariableInfo? {
            val o = e as? JsonObject ?: return null
            return DebugVariableInfo(
                name = o.str("name") ?: return null,
                value = o.str("value") ?: "",
                type = o.str("type") ?: "",
                children = list(o["children"]),
            )
        }

        fun list(e: JsonElement?): List<DebugVariableInfo> = (e as? JsonArray)?.mapNotNull { parse(it) } ?: emptyList()
    }
}

/** `{line, verified}` of `debug.setBreakpoints` / `debug.breakpoints` (1-based line). */
data class DebugBreakpointInfo(val line: Int, val verified: Boolean) {
    companion object {
        fun list(e: JsonElement?): List<DebugBreakpointInfo> = (e as? JsonArray)?.mapNotNull { b ->
            val o = b as? JsonObject ?: return@mapNotNull null
            DebugBreakpointInfo(o.int("line") ?: return@mapNotNull null, o.bool("verified") ?: false)
        } ?: emptyList()
    }
}

/** HubOS program slot (`slots.list`). */
data class SlotInfo(val slot: Int, val name: String?, val size: Int?, val used: Boolean)

/** Bridge → IDE notifications (§6). `deviceId` is null when not device-specific. */
sealed class BridgeEvent {
    abstract val deviceId: String?

    data class DeviceFound(override val deviceId: String?, val device: DeviceInfo) : BridgeEvent()
    data class DeviceLost(override val deviceId: String?) : BridgeEvent()
    data class ScanState(override val deviceId: String?, val scanning: Boolean) : BridgeEvent()
    data class ConnectionState(override val deviceId: String?, val state: String, val device: DeviceInfo?) : BridgeEvent()
    data class Stdout(override val deviceId: String?, val text: String) : BridgeEvent()
    data class Stderr(override val deviceId: String?, val text: String) : BridgeEvent()
    /** [mode] is "program" (also when the bridge omits it) or "repl". */
    data class ProgramState(
        override val deviceId: String?,
        val state: String,
        val file: String?,
        val message: String?,
        val mode: String = MODE_PROGRAM,
    ) : BridgeEvent() {
        val isRepl get() = mode == MODE_REPL
    }
    data class Plot(
        override val deviceId: String?,
        val kind: String,
        val columns: List<String>?,
        val rows: List<List<Double?>>?,
        val row: List<Double?>?,
    ) : BridgeEvent()
    /** `plot.export` wrote [path] ([streaming]: rows are still appended; a final event with false follows). */
    data class DatalogFile(override val deviceId: String?, val path: String, val streaming: Boolean, val rows: Int?) : BridgeEvent()
    data class Log(override val deviceId: String?, val message: String, val file: String?, val line: Int?) : BridgeEvent() {
        val isClear get() = message == "\u001bc"
    }
    data class Diagnostic(override val deviceId: String?, val diagnostic: DiagnosticInfo?) : BridgeEvent()
    data class Status(override val deviceId: String?, val show: Boolean?, val text: String?, val tooltip: String?, val message: String?) : BridgeEvent()
    data class Refresh(override val deviceId: String?, val staleCheck: Boolean, val statusOnly: Boolean) : BridgeEvent()
    data class Progress(
        override val deviceId: String?,
        /** Opaque; pass back unchanged to [BridgeApi.cancelProgress]. */
        val progressId: JsonElement,
        val kind: String,
        val title: String?,
        val cancellable: Boolean,
        val message: String?,
        val increment: Double?,
    ) : BridgeEvent()
    /** Upstream ran a command the IDE implements (`command` notification), e.g. [PROMPT_DEVICE_NOTIFICATION_PLOT_FILTER]. */
    data class Command(override val deviceId: String?, val command: String) : BridgeEvent()
    /** `debug.breakpointLines`: the lines of [file] the hub can stop on (after compiling). */
    data class DebugBreakpointLines(override val deviceId: String?, val file: String, val lines: List<Int>) : BridgeEvent()
    /** `debug.breakpoints`: verification of [file]'s breakpoints changed. */
    data class DebugBreakpoints(override val deviceId: String?, val file: String, val breakpoints: List<DebugBreakpointInfo>) : BridgeEvent()
    /** `debug.stopped`; [sessionId] as sent (opaque text), [line] 1-based. */
    data class DebugStopped(
        override val deviceId: String?,
        val sessionId: String?,
        val reason: String,
        val file: String,
        val line: Int,
        val variables: List<DebugVariableInfo>,
        val message: String?,
    ) : BridgeEvent()
    /** `debug.terminated`: "finished" | "error" | "stopped" | "disconnected". */
    data class DebugTerminated(override val deviceId: String?, val sessionId: String?, val reason: String) : BridgeEvent()
    data class Unknown(override val deviceId: String?, val method: String, val params: JsonElement?) : BridgeEvent()

    companion object {
        const val MODE_PROGRAM = "program"
        const val MODE_REPL = "repl"
        const val PROMPT_DEVICE_NOTIFICATION_PLOT_FILTER = "promptDeviceNotificationPlotFilter"

        fun parse(method: String, params: JsonElement?): BridgeEvent {
            val p = params.asObject()
            val dev = p.str("deviceId")
            return when (method) {
                "deviceFound" -> DeviceInfo.parse(p["device"])?.let { DeviceFound(dev, it) } ?: Unknown(dev, method, params)
                "deviceLost" -> DeviceLost(dev)
                "scanState" -> ScanState(dev, p.bool("scanning") ?: false)
                "connectionState" -> ConnectionState(dev, p.str("state") ?: "", DeviceInfo.parse(p["device"]))
                "stdout" -> Stdout(dev, p.str("text") ?: "")
                "stderr" -> Stderr(dev, p.str("text") ?: "")
                "programState" -> ProgramState(dev, p.str("state") ?: "", p.str("file"), p.str("message"), p.str("mode") ?: MODE_PROGRAM)
                "plot" -> Plot(
                    dev, p.str("kind") ?: "",
                    (p["columns"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: "" },
                    (p["rows"] as? JsonArray)?.map { numbers(it) },
                    (p["row"] as? JsonArray)?.let { numbers(it) },
                )
                "datalogFile" -> p.str("path")?.let { DatalogFile(dev, it, p.bool("streaming") ?: false, p.int("rows")) }
                    ?: Unknown(dev, method, params)
                "log" -> Log(dev, p.str("message") ?: "", p.str("file"), p.int("line"))
                "diagnostic" -> Diagnostic(
                    dev,
                    (p["diagnostic"] as? JsonObject)?.let { DiagnosticInfo(it.str("file") ?: "", it.int("line"), it.str("message") ?: "") },
                )
                "command" -> p.str("command")?.let { Command(dev, it) } ?: Unknown(dev, method, params)
                "status" -> Status(dev, p.bool("show"), p.str("text"), p.str("tooltip"), p.str("message"))
                "refresh" -> Refresh(dev, p.bool("staleCheck") ?: false, p.bool("statusOnly") ?: false)
                "debug.breakpointLines" -> p.str("file")?.let { f ->
                    DebugBreakpointLines(dev, f, (p["lines"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: emptyList())
                } ?: Unknown(dev, method, params)
                "debug.breakpoints" -> p.str("file")?.let { DebugBreakpoints(dev, it, DebugBreakpointInfo.list(p["breakpoints"])) }
                    ?: Unknown(dev, method, params)
                "debug.stopped" -> {
                    val f = p.str("file")
                    val line = p.int("line")
                    if (f == null || line == null) Unknown(dev, method, params)
                    else DebugStopped(dev, p.str("sessionId"), p.str("reason") ?: "", f, line, DebugVariableInfo.list(p["variables"]), p.str("message"))
                }
                "debug.terminated" -> DebugTerminated(dev, p.str("sessionId"), p.str("reason") ?: "")
                "ui.progress" -> Progress(
                    dev, p["progressId"] ?: JsonNull, p.str("kind") ?: "", p.str("title"),
                    p.bool("cancellable") ?: false, p.str("message"), (p["increment"] as? JsonPrimitive)?.doubleOrNull,
                )
                else -> Unknown(dev, method, params)
            }
        }

        private fun numbers(e: JsonElement): List<Double?> =
            (e as? JsonArray)?.map { (it as? JsonPrimitive)?.doubleOrNull } ?: emptyList()
    }
}

/** Typed IDE → bridge calls (§4, §5). */
class BridgeApi(val connection: RpcConnection) {
    suspend fun initialize(
        workspaceRoots: List<String> = emptyList(),
        settings: Map<String, JsonElement> = emptyMap(),
        clientName: String = "IntelliJ",
        clientVersion: String? = null,
    ): InitializeResult {
        val r = connection.request("initialize", buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            put("workspaceRoots", buildJsonArray { workspaceRoots.forEach { add(JsonPrimitive(it)) } })
            put("settings", JsonObject(settings))
            put("clientInfo", buildJsonObject {
                put("name", clientName)
                clientVersion?.let { put("version", it) }
            })
        }).asObject()
        val caps = r["capabilities"].asObject()
        return InitializeResult(
            protocolVersion = r.int("protocolVersion") ?: 0,
            bridgeVersion = r.str("bridgeVersion") ?: "",
            methods = caps.strings("methods"),
            layers = caps.strings("layers"),
        )
    }

    suspend fun shutdown(timeoutMs: Long = 10_000) {
        connection.request("shutdown", JsonObject(emptyMap()), timeoutMs)
    }

    suspend fun ping(): PingResult {
        val r = connection.request("ping").asObject()
        return PingResult(r.bool("pong") ?: false, (r["time"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong())
    }

    /** [action] "start" | "stop" | null (snapshot only). */
    suspend fun scan(action: String? = "start", timeoutMs: Long? = null): ScanResult {
        val r = connection.request("scan", buildJsonObject {
            action?.let { put("action", it) }
            timeoutMs?.let { put("timeoutMs", it) }
        }).asObject()
        return ScanResult(r.bool("scanning") ?: false, (r["devices"] as? JsonArray)?.mapNotNull { DeviceInfo.parse(it) } ?: emptyList())
    }

    suspend fun connect(deviceId: String, timeoutMs: Long = 10_000): ConnectResult {
        val r = connection.request("connect", buildJsonObject {
            put("deviceId", deviceId)
            put("timeoutMs", timeoutMs)
        }, timeoutMs + 50_000).asObject()
        val info = (r["info"] as? JsonArray)?.mapNotNull { pair ->
            val a = pair as? JsonArray ?: return@mapNotNull null
            if (a.size < 2) null else a[0].text() to a[1].text()
        } ?: emptyList()
        return ConnectResult(DeviceInfo.parse(r["device"]), info)
    }

    suspend fun disconnect() {
        connection.request("disconnect", JsonObject(emptyMap()), 20_000)
    }

    /**
     * Resolves once the program has started. Generous timeout: the bridge may ask the user
     * (`ui.quickPick` for a slot) before it answers.
     */
    suspend fun compileAndRun(file: String, slot: Int? = null, documents: List<DocumentText>? = null, timeoutMs: Long = 10 * 60_000): RunResult {
        val r = connection.request("compileAndRun", buildJsonObject {
            put("file", file)
            slot?.let { put("slot", it) }
            documents?.let { docs ->
                put("documents", buildJsonArray {
                    docs.forEach { d -> add(buildJsonObject { put("path", d.path); put("text", d.text) }) }
                })
            }
        }, timeoutMs).asObject()
        return RunResult(r.str("deviceId"), r.str("file"), r.str("filename"), r.int("slot"), r.int("size"))
    }

    suspend fun start(slot: Int? = null) {
        connection.request("start", buildJsonObject { slot?.let { put("slot", it) } })
    }

    suspend fun stop() {
        connection.request("stop")
    }

    /** HubOS only; Pybricks hubs fail with NotSupported (-32013). */
    suspend fun slotsList(): List<SlotInfo> {
        val r = connection.request("slots.list", JsonObject(emptyMap()), 30_000).asObject()
        return (r["slots"] as? JsonArray)?.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val slot = o.int("slot") ?: return@mapNotNull null
            SlotInfo(slot, o.str("name"), o.int("size"), o.bool("used") ?: (o.str("name") != null))
        } ?: emptyList()
    }

    suspend fun slotsMove(from: Int, to: Int) {
        connection.request("slots.move", buildJsonObject { put("from", from); put("to", to) }, 30_000)
    }

    /** Clears one [slot], or every slot when [slot] is null. */
    suspend fun slotsClear(slot: Int?) {
        connection.request("slots.clear", buildJsonObject {
            if (slot != null) put("slot", slot) else put("all", true)
        }, 60_000)
    }

    /** Starts the hub's interactive REPL; output arrives as `stdout`, state as `programState` with mode "repl". */
    suspend fun replOpen() {
        connection.request("repl.open", JsonObject(emptyMap()), 30_000)
    }

    /** [text] exactly as typed plus "\n"; Ctrl-C = "\u0003", Ctrl-D = "\u0004". */
    suspend fun replWrite(text: String) {
        connection.request("repl.write", buildJsonObject { put("text", text) })
    }

    suspend fun replClose() {
        connection.request("repl.close", JsonObject(emptyMap()), 30_000)
    }

    /** Input for the running program; same conventions as [replWrite]. Fails with NotRunning (-32014). */
    suspend fun stdinWrite(text: String) {
        connection.request("stdin.write", buildJsonObject { put("text", text) })
    }

    /** LEGO file → Python, pseudocode, preview and call graph. [contentBase64] replaces reading [path]. */
    suspend fun convert(path: String, contentBase64: String? = null, timeoutMs: Long = 60_000): ConvertResult {
        val r = connection.request("convert", buildJsonObject {
            put("path", path)
            contentBase64?.let { put("contentBase64", it) }
        }, timeoutMs)
        return ConvertResult.parse(r)
    }

    /** Import graph of [file] and its local modules; [documents] shadow disk content (unsaved buffers). */
    suspend fun analyzeImports(file: String, documents: List<DocumentText>? = null, timeoutMs: Long = 60_000): ImportGraph {
        val r = connection.request("analyzeImports", buildJsonObject {
            put("file", file)
            documents?.let { docs ->
                put("documents", buildJsonArray {
                    docs.forEach { d -> add(buildJsonObject { put("path", d.path); put("text", d.text) }) }
                })
            }
        }, timeoutMs).asObject()
        val modules = (r["modules"] as? JsonArray)?.mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            ModuleRef(o.str("name") ?: "", o.str("path") ?: return@mapNotNull null)
        } ?: emptyList()
        return ImportGraph(r.str("svg") ?: "", r.str("dot"), modules)
    }

    /** Current datalog (`plot.get`, ≤ 10000 rows). */
    suspend fun plotGet(): PlotSnapshot {
        val r = connection.request("plot.get", JsonObject(emptyMap())).asObject()
        return PlotSnapshot(
            (r["columns"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: "" } ?: emptyList(),
            (r["rows"] as? JsonArray)?.map { row -> (row as? JsonArray)?.map { (it as? JsonPrimitive)?.doubleOrNull } ?: emptyList() }
                ?: emptyList(),
        )
    }

    /** Upstream *Clear datalog*: the bridge answers with a reset `plot start` notification. */
    suspend fun plotClear() {
        connection.request("plot.clear", JsonObject(emptyMap()))
    }

    /** Writes `<folder>/datalog-<date>-<time>.csv`; null when there is no data. `datalogFile` notifications follow. */
    suspend fun plotExport(folder: String?): String? {
        val r = connection.request("plot.export", buildJsonObject { folder?.let { put("folder", it) } }, 60_000).asObject()
        return r.str("path")
    }

    /** Runs device detection on a connected Pybricks hub (≤ 10 s in the hub REPL); empty result otherwise. */
    suspend fun autodetect(timeoutMs: Long = 30_000): AutodetectResult =
        AutodetectResult.parse(connection.request("autodetect", JsonObject(emptyMap()), timeoutMs))

    /** [params] as in docs/rpc-protocol.md (`hubType`, `devices`, `wheelDiameter`, `axleTrack`, `targetDir`, `filename`). */
    suspend fun autodetectCreateTemplate(params: JsonObject): TemplateResult {
        val r = connection.request("autodetect.createTemplate", params, 60_000).asObject()
        return TemplateResult(r.str("path"), r.str("code") ?: "")
    }

    /** Upstream plot-filter QuickPick items; fails with NotConnected (-32011) without a hub. */
    suspend fun deviceNotificationsFields(): DeviceNotificationFields =
        DeviceNotificationFields.parse(connection.request("deviceNotifications.fields", JsonObject(emptyMap())))

    /** Stores the filter (labels joined with ", "), re-arms device notifications and resets the plot if it changed. */
    suspend fun deviceNotificationsSetFilter(filter: String) {
        connection.request("deviceNotifications.setFilter", buildJsonObject { put("filter", filter) })
    }

    /**
     * `debug.start` (Pybricks hubs): compiles with debug traps and starts the program; resolves once it runs.
     * [breakpoints] maps absolute file paths to 1-based lines. Returns the session id as text (opaque), or null.
     */
    suspend fun debugStart(
        file: String,
        documents: List<DocumentText>?,
        breakpoints: Map<String, List<Int>>,
        stopOnEntry: Boolean,
        timeoutMs: Long = 10 * 60_000,
    ): String? {
        val r = connection.request("debug.start", buildJsonObject {
            put("file", file)
            documents?.let { docs ->
                put("documents", buildJsonArray {
                    docs.forEach { d -> add(buildJsonObject { put("path", d.path); put("text", d.text) }) }
                })
            }
            put("breakpoints", buildJsonArray {
                breakpoints.forEach { (f, lines) ->
                    add(buildJsonObject {
                        put("file", f)
                        put("lines", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
                    })
                }
            })
            put("stopOnEntry", stopOnEntry)
        }, timeoutMs).asObject()
        return r.str("sessionId")
    }

    /** Replaces all breakpoints of [file] (1-based [lines]); allowed with or without a session. */
    suspend fun debugSetBreakpoints(file: String, lines: List<Int>): List<DebugBreakpointInfo> {
        val r = connection.request("debug.setBreakpoints", buildJsonObject {
            put("file", file)
            put("lines", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
        }).asObject()
        return DebugBreakpointInfo.list(r["breakpoints"])
    }

    suspend fun debugContinue() {
        connection.request("debug.continue")
    }

    suspend fun debugStep() {
        connection.request("debug.step")
    }

    suspend fun debugPause() {
        connection.request("debug.pause")
    }

    /** [value] is Python literal text; returns the variable as the hub now reports it (null if the bridge omitted it). */
    suspend fun debugSetVariable(name: String, value: String): DebugVariableInfo? {
        val r = connection.request("debug.setVariable", buildJsonObject {
            put("name", name)
            put("value", value)
        }).asObject()
        return DebugVariableInfo.parse(r["variable"])
    }

    suspend fun debugStop() {
        connection.request("debug.stop")
    }

    /** Full setting keys; [JsonNull] resets to default. */
    suspend fun updateSettings(settings: Map<String, JsonElement>) {
        connection.request("settings.update", buildJsonObject { put("settings", JsonObject(settings)) })
    }

    /** Blocking write; call off the EDT. */
    fun cancelProgress(progressId: JsonElement) {
        connection.notify("ui.cancelProgress", buildJsonObject { put("progressId", progressId) })
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
private fun JsonElement.text(): String = (this as? JsonPrimitive)?.contentOrNull ?: toString()

package dev.jbport.robothub.autodetect

import dev.jbport.robothub.bridge.AutodetectResult
import dev.jbport.robothub.bridge.HubTypeRef
import dev.jbport.robothub.bridge.RpcErrorCodes
import dev.jbport.robothub.bridge.RpcException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** What follows an `autodetect` result (upstream `selectHubTemplate`). */
sealed interface AutodetectStep {
    /** No hub type detected: ask (upstream quick pick over `hubTypes`). */
    data class PickHubType(val choices: List<HubTypeRef>) : AutodetectStep
    /** A hub type and 2+ motors: show the AutoDetectWebview with this `initialize` message. */
    data class ShowSizingPage(val hubType: String, val initialize: JsonObject) : AutodetectStep
    /** Straight to `autodetect.createTemplate`. */
    data class CreateTemplate(val hubType: String) : AutodetectStep
}

/** Answer of the AutoDetectWebview (`submit` in mm, or `cancel` → upstream defaults). */
sealed interface SizingAnswer {
    data class Submit(val wheelDiameter: Double, val axleTrack: Double) : SizingAnswer
    data object Cancel : SizingAnswer
}

/** Pure decision logic of *Detect Hub and Create Program…* (docs/rpc-protocol.md, docs/webview-messages.md §4). */
object AutodetectFlow {
    const val HUB_TYPE_PLACEHOLDER = "Select the hub type for your Pybricks program"

    fun firstStep(r: AutodetectResult): AutodetectStep {
        val hubType = r.hubType ?: return AutodetectStep.PickHubType(r.hubTypes)
        val sizing = r.sizing ?: return AutodetectStep.CreateTemplate(hubType.hubType)
        return AutodetectStep.ShowSizingPage(hubType.hubType, initializeMessage(sizing))
    }

    /** `sizing` is the `initialize` payload minus `command`. */
    fun initializeMessage(sizing: JsonObject): JsonObject = JsonObject(mapOf("command" to JsonPrimitive("initialize")) + sizing)

    /** A page → host message, or null for anything else. Invalid sizes count as cancel (upstream defaults). */
    fun parsePageMessage(message: JsonElement): SizingAnswer? {
        val o = message as? JsonObject ?: return null
        return when ((o["command"] as? JsonPrimitive)?.contentOrNull) {
            "submit" -> {
                val wd = (o["wheelDiameter"] as? JsonPrimitive)?.doubleOrNull
                val at = (o["axleTrack"] as? JsonPrimitive)?.doubleOrNull
                if (wd != null && at != null && wd.isFinite() && at.isFinite() && wd > 0 && at > 0) SizingAnswer.Submit(wd, at)
                else SizingAnswer.Cancel
            }
            "cancel" -> SizingAnswer.Cancel
            else -> null
        }
    }

    /** `autodetect.createTemplate` params; sizes only after a submit (cancel leaves them out). */
    fun templateParams(hubType: String?, devices: JsonArray, answer: SizingAnswer?, targetDir: String): JsonObject =
        buildJsonObject {
            hubType?.let { put("hubType", it) }
            if (devices.isNotEmpty()) put("devices", devices)
            if (answer is SizingAnswer.Submit) {
                put("wheelDiameter", answer.wheelDiameter)
                put("axleTrack", answer.axleTrack)
            }
            put("targetDir", targetDir)
        }

    fun errorMessage(e: RpcException): String = when (e.code) {
        RpcErrorCodes.NOT_CONNECTED -> "Connect to a hub first: device detection needs a connected Pybricks hub."
        RpcErrorCodes.NOT_SUPPORTED -> "This hub cannot detect its devices: detection needs a Pybricks hub with a REPL."
        RpcErrorCodes.BUSY -> "Stop the running program (or close the REPL) first, then try again."
        else -> "Hub detection failed: ${e.message}"
    }
}

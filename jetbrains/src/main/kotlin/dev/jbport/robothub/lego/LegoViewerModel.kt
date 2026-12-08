package dev.jbport.robothub.lego

import dev.jbport.robothub.bridge.ConvertResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** View order and rotation of upstream `BlocklypyViewerProvider` (`nextView`, `guardViewType`). */
object LegoViews {
    const val PREVIEW = "preview"
    const val PSEUDO = "pseudo"
    const val PYCODE = "pycode"
    const val GRAPH = "graph"
    const val LOADING = "loading"
    val ORDER = listOf(PREVIEW, PSEUDO, PYCODE, GRAPH)

    fun next(view: String?, step: Int = 1): String {
        val i = ORDER.indexOf(view)
        val n = ORDER.size
        return ORDER[(((i + step) % n) + n) % n]
    }

    /**
     * [current] if it has content, else the next view with content in direction [step]; null if none has any.
     * (Upstream always searches forward, so "previous" gets stuck on an EV3 file without preview; this doesn't.)
     */
    fun guard(hasContent: (String) -> Boolean, current: String?, step: Int = 1): String? {
        if (current != null && current in ORDER && hasContent(current)) return current
        var v = current
        repeat(ORDER.size) {
            val n = next(v, step)
            v = n
            if (hasContent(n)) return n
        }
        return null
    }
}

/**
 * What the LEGO viewer shows; plain logic, no UI. [preferredView] is the view restored from the editor state.
 * Thread-safe (the conversion finishes on a background thread, actions read it on the BGT).
 */
class LegoViewerModel(@Volatile var preferredView: String? = null) {
    /** One `showView` message for the Blocklypy webview. [content] null = key omitted. */
    data class ShowView(val view: String, val content: String?) {
        fun toJson(): JsonObject = buildJsonObject {
            put("command", "showView")
            put("view", view)
            if (content != null) put("content", content)
        }
    }

    var result: ConvertResult? = null
        @Synchronized get
        private set
    var error: String? = null
        @Synchronized get
        private set
    /** Current view id, or [LegoViews.LOADING] before the first conversion / while an error is shown. */
    var view: String = LegoViews.LOADING
        @Synchronized get
        private set

    @Synchronized fun hasContent(view: String): Boolean = result?.content(view) != null

    /** New conversion: keep the current (or restored) view if it still has content, else the first one. */
    @Synchronized fun converted(r: ConvertResult): ShowView {
        result = r
        error = null
        val wanted = view.takeIf { it in LegoViews.ORDER } ?: preferredView
        val target = wanted?.takeIf { r.content(it) != null }
            ?: r.views.firstOrNull { r.content(it) != null }
            ?: LegoViews.guard({ r.content(it) != null }, LegoViews.PREVIEW)
        if (target == null) {
            error = "${r.filename ?: "This file"} has nothing to show."
            view = LegoViews.LOADING
        } else {
            view = target
        }
        return current()
    }

    /** Conversion failed: an error page (in the preview area) instead of stale content. */
    @Synchronized fun failed(fileName: String, message: String): ShowView {
        result = null
        error = "Could not convert $fileName: $message"
        view = LegoViews.LOADING
        return current()
    }

    /** User picked [target]; null if it has no content (nothing to post). */
    @Synchronized fun select(target: String): ShowView? {
        if (!hasContent(target)) return null
        view = target
        preferredView = target
        return current()
    }

    /** Next/previous view with content (upstream `rotateViewsAsync`). */
    @Synchronized fun rotate(forward: Boolean): ShowView? {
        val r = result ?: return null
        val step = if (forward) 1 else -1
        val target = LegoViews.guard({ r.content(it) != null }, LegoViews.next(view, step), step) ?: return null
        return select(target)
    }

    /** The message that reproduces the current state (sent again when the page reloads). */
    @Synchronized fun current(): ShowView {
        error?.let { return ShowView(LegoViews.PREVIEW, it) }
        val r = result ?: return ShowView(LegoViews.LOADING, null)
        return ShowView(view, r.content(view))
    }
}

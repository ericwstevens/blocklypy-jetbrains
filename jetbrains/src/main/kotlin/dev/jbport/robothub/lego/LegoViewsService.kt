package dev.jbport.robothub.lego

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Owns the coroutine scope of the LEGO viewer and Python preview editors of one project. */
@Service(Service.Level.PROJECT)
class LegoViewsService(val cs: CoroutineScope) {
    /** A child scope for one editor; cancel it when the editor is disposed. */
    fun editorScope(): CoroutineScope = CoroutineScope(cs.coroutineContext + SupervisorJob(cs.coroutineContext.job))

    companion object {
        fun getInstance(project: Project): LegoViewsService = project.service()
    }
}

/**
 * Runs [action] in [scope] after [delayMs] without further [request]s (debounce); never runs two at once.
 * `request(immediate = true)` skips the wait (first load). Exceptions are logged.
 */
class Debouncer(scope: CoroutineScope, private val delayMs: Long, private val action: suspend () -> Unit) {
    private val signals = Channel<Boolean>(Channel.CONFLATED)

    init {
        scope.launch {
            while (true) {
                var immediate = signals.receive()
                if (!immediate) {
                    while (true) {
                        val again = withTimeoutOrNull(delayMs) { signals.receive() } ?: break
                        if (again) immediate = true
                        if (immediate) break
                    }
                }
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger<Debouncer>().warn(e)
                }
            }
        }
    }

    fun request(immediate: Boolean = false) {
        signals.trySend(immediate)
    }
}

package dev.jbport.robothub.bridge

import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** JSON-RPC error codes of docs/rpc-protocol.md §3. */
object RpcErrorCodes {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val NOT_IMPLEMENTED = -32001
    const val NOT_INITIALIZED = -32002
    const val BUSY = -32003
    const val CANCELLED = -32004
    const val TIMEOUT = -32005
    const val HUB_NOT_FOUND = -32010
    const val NOT_CONNECTED = -32011
    const val CONNECT_FAILED = -32012
    const val NOT_SUPPORTED = -32013
    const val NOT_RUNNING = -32014
    const val NO_DEBUG_SESSION = -32015
    const val COMPILE_ERROR = -32020
    const val RUN_ERROR = -32021
    const val CONVERT_ERROR = -32022
    const val FILE_NOT_FOUND = -32030
}

class RpcException(val code: Int, message: String, val data: JsonElement? = null) : Exception(message) {
    override fun toString() = "RpcException($code, $message${data?.let { ", data=$it" } ?: ""})"
}

/** Handles a peer→us request; return the `result` or throw [RpcException]. */
typealias RpcRequestHandler = suspend (method: String, params: JsonElement?) -> JsonElement

/** Called on the reader thread in arrival order; must not block. */
typealias RpcNotificationHandler = (method: String, params: JsonElement?) -> Unit

/**
 * NDJSON JSON-RPC 2.0 peer (docs/rpc-protocol.md §1) over a stream pair.
 *
 * A dedicated daemon thread reads lines; responses complete pending [request]s, notifications go to
 * [onNotification] synchronously (in order), and incoming requests run concurrently in [scope], so the
 * reader never waits for a response. Our request ids are numbers.
 */
class RpcConnection(
    input: InputStream,
    output: OutputStream,
    private val scope: CoroutineScope,
    private val name: String = "bridge-rpc",
    private val onRequest: RpcRequestHandler = { m, _ -> throw RpcException(RpcErrorCodes.METHOD_NOT_FOUND, "$m not supported") },
    private val onNotification: RpcNotificationHandler = { _, _ -> },
) {
    private val reader = input.bufferedReader(Charsets.UTF_8)
    private val writer = output.bufferedWriter(Charsets.UTF_8)
    private val writeLock = Any()
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val closedFlag = AtomicBoolean(false)

    /** Completes when the input reaches EOF / fails or [close] is called. */
    val closed = CompletableDeferred<Unit>()

    private val readerThread = Thread(::readLoop, name).apply { isDaemon = true }

    fun start(): RpcConnection = apply { readerThread.start() }

    suspend fun request(method: String, params: JsonElement? = JsonObject(emptyMap()), timeoutMs: Long = DEFAULT_TIMEOUT_MS): JsonElement {
        if (closedFlag.get()) throw RpcException(RpcErrorCodes.CANCELLED, "connection closed")
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            val msg = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            }
            withContext(Dispatchers.IO) { send(msg) }
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw RpcException(RpcErrorCodes.TIMEOUT, "$method: no response within $timeoutMs ms")
        } finally {
            pending.remove(id)
        }
    }

    /** Sends a notification (blocking write; call off the EDT). */
    fun notify(method: String, params: JsonElement? = JsonObject(emptyMap())) {
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            if (params != null) put("params", params)
        })
    }

    /** Closes the output (the bridge then exits) and fails pending requests with `Cancelled`. */
    fun close() {
        try {
            synchronized(writeLock) { writer.close() }
        } catch (_: IOException) {
        }
        markClosed()
    }

    private fun send(msg: JsonElement) {
        val line = JSON.encodeToString(JsonElement.serializer(), msg)
        try {
            synchronized(writeLock) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        } catch (e: IOException) {
            markClosed()
            throw RpcException(RpcErrorCodes.CANCELLED, "connection closed: ${e.message}")
        }
    }

    private fun readLoop() {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                try {
                    dispatch(line.trimEnd('\r'))
                } catch (e: Exception) {
                    LOG.warn("$name: failed to handle line: ${line.take(200)}", e)
                }
            }
        } catch (e: IOException) {
            if (!closedFlag.get()) LOG.info("$name: read failed: ${e.message}")
        } finally {
            markClosed()
        }
    }

    private fun dispatch(line: String) {
        val msg = try {
            JSON.parseToJsonElement(line) as? JsonObject
        } catch (e: Exception) {
            null
        }
        if (msg == null) {
            LOG.warn("$name: ignoring non-JSON-RPC line: ${line.take(200)}")
            return
        }
        val method = (msg["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = msg["id"]
        when {
            method != null && id != null && id !is JsonNull -> handleRequest(id, method, msg["params"])
            method != null -> onNotification(method, msg["params"])
            id != null -> handleResponse(id, msg)
            else -> LOG.warn("$name: ignoring message without method or id: ${line.take(200)}")
        }
    }

    private fun handleResponse(id: JsonElement, msg: JsonObject) {
        val key = (id as? JsonPrimitive)?.longOrNull
        val deferred = key?.let { pending[it] }
        if (deferred == null) {
            LOG.info("$name: response for unknown id $id")
            return
        }
        val error = msg["error"] as? JsonObject
        if (error != null) {
            deferred.completeExceptionally(
                RpcException(
                    (error["code"] as? JsonPrimitive)?.intOrNull ?: RpcErrorCodes.INTERNAL_ERROR,
                    (error["message"] as? JsonPrimitive)?.contentOrNull ?: "unknown error",
                    error["data"],
                ),
            )
        } else {
            deferred.complete(msg["result"] ?: JsonNull)
        }
    }

    private fun handleRequest(id: JsonElement, method: String, params: JsonElement?) {
        scope.launch {
            val response = try {
                val result = onRequest(method, params)
                buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val err = e as? RpcException ?: RpcException(RpcErrorCodes.INTERNAL_ERROR, e.message ?: e.toString())
                if (e !is RpcException) LOG.warn("$name: handler for $method failed", e)
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", buildJsonObject {
                        put("code", err.code)
                        put("message", err.message ?: "")
                        err.data?.let { put("data", it) }
                    })
                }
            }
            withContext(Dispatchers.IO) {
                try {
                    send(response)
                } catch (e: RpcException) {
                    LOG.info("$name: could not answer $method: ${e.message}")
                }
            }
        }
    }

    private fun markClosed() {
        if (!closedFlag.compareAndSet(false, true)) return
        val ex = RpcException(RpcErrorCodes.CANCELLED, "connection closed")
        pending.values.forEach { it.completeExceptionally(ex) }
        closed.complete(Unit)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        internal val JSON = Json { ignoreUnknownKeys = true }
        private val LOG = logger<RpcConnection>()
    }
}

internal fun JsonElement?.asObject(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

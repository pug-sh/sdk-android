package sh.pug.android.internal.transport

import android.net.TrafficStats
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import sh.pug.android.SDK_VERSION
import sh.pug.android.internal.wire.BatchCreateResponse
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.HelloRequest
import sh.pug.android.internal.wire.HelloResponse
import sh.pug.android.internal.wire.IdentifyRequest
import sh.pug.android.internal.wire.ProtoDecodeException
import sh.pug.android.internal.wire.Wire

internal const val DEFAULT_BATCH_TIMEOUT_MILLIS: Long = 10_000L
internal const val DEFAULT_IDENTIFY_TIMEOUT_MILLIS: Long = 15_000L

// "PUG" in ASCII; tags from 0xFFFFFF00 up are reserved for the system.
internal const val TRAFFIC_STATS_TAG: Int = 0x505547

internal class HttpTransport(
    endpoint: String,
    private val apiKey: String,
    private val batchTimeoutMillis: Long = DEFAULT_BATCH_TIMEOUT_MILLIS,
    private val identifyTimeoutMillis: Long = DEFAULT_IDENTIFY_TIMEOUT_MILLIS,
    private val executor: Executor = Dispatchers.IO.asExecutor(),
    private val openConnection: (URL) -> URLConnection = URL::openConnection,
) : Transport {
    private val baseUrl = endpoint.trimEnd('/')

    override suspend fun sendBatch(events: List<Event>): BatchCreateResponse? {
        val body = encode { Wire.encodeBatchCreateRequest(events) }
        val response = unary(BATCH_CREATE_PATH, body, batchTimeoutMillis)
        return try {
            Wire.decodeBatchCreateResponse(response.body)
        } catch (e: ProtoDecodeException) {
            null
        }
    }

    override suspend fun identify(request: IdentifyRequest) {
        val body = encode { Wire.encodeIdentifyRequest(request) }
        unary(IDENTIFY_PATH, body, identifyTimeoutMillis)
    }

    // Hello is a public RPC, so it goes without the key. Unlike an acknowledgement, an answer that can't
    // be read whole is no answer: retry it. A cut one would decode as a shorter list, and a package
    // missing from it would read as one to hold.
    override suspend fun hello(request: HelloRequest): HelloResponse {
        val body = encode { Wire.encodeHelloRequest(request) }
        val response = unary(HELLO_PATH, body, batchTimeoutMillis, withApiKey = false)
        if (response.isCut) {
            throw TransportException(
                RpcCode.UNAVAILABLE,
                "the server's CheckCompatibility answer was cut off at the size cap",
            )
        }
        return try {
            Wire.decodeHelloResponse(response.body)
        } catch (e: ProtoDecodeException) {
            throw TransportException(RpcCode.UNAVAILABLE, "could not decode the server's CheckCompatibility answer", e)
        }
    }

    // An encoding failure repeats identically on every retry, so it is permanent.
    private inline fun encode(block: () -> ByteArray): ByteArray = try {
        block()
    } catch (t: Throwable) {
        throw TransportException(RpcCode.INTERNAL, "could not encode the request", t, isPermanent = true)
    }

    private suspend fun unary(
        path: String,
        body: ByteArray,
        timeoutMillis: Long,
        withApiKey: Boolean = true,
    ): RawResponse {
        val connection = open(path, body.size, timeoutMillis, withApiKey)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val response =
            try {
                withTimeout(timeoutMillis) { exchange(connection, body, deadlineNanos) }
            } catch (e: TimeoutCancellationException) {
                throw TransportException(RpcCode.DEADLINE_EXCEEDED, "request timed out after $timeoutMillis ms", e)
            }
        if (response.status !in 200..299) throw errorFrom(response)
        // A 2xx that is not protobuf comes from something between us and the server (a captive
        // portal, a proxy), which goes away when the network changes: retry rather than drop.
        if (!isProtobuf(response.contentType)) {
            throw TransportException(
                RpcCode.UNAVAILABLE,
                "expected a protobuf response but got content-type \"${response.contentType}\"",
            )
        }
        return response
    }

    private fun open(path: String, contentLength: Int, timeoutMillis: Long, withApiKey: Boolean): HttpURLConnection {
        val connection =
            try {
                openConnection(URL(baseUrl + path)) as HttpURLConnection
            } catch (e: MalformedURLException) {
                throw TransportException(RpcCode.INVALID_ARGUMENT, "invalid endpoint URL", e)
            } catch (e: ClassCastException) {
                throw TransportException(RpcCode.INVALID_ARGUMENT, "endpoint is not an http(s) URL", e)
            } catch (e: IOException) {
                throw TransportException(RpcCode.UNAVAILABLE, "could not open a connection", e)
            }
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.useCaches = false
        connection.connectTimeout = timeoutMillis.toInt()
        connection.readTimeout = timeoutMillis.toInt()
        connection.setFixedLengthStreamingMode(contentLength)
        connection.setRequestProperty("Content-Type", "application/proto")
        connection.setRequestProperty("Connect-Protocol-Version", "1")
        if (withApiKey) connection.setRequestProperty("X-Api-Key", apiKey)
        connection.setRequestProperty("User-Agent", USER_AGENT)
        return connection
    }

    // Socket reads ignore thread interrupts, so a timeout or cancellation unblocks the executor thread
    // by disconnecting; its late result then lands on a cancelled continuation and is dropped.
    // Disconnecting before the connection opens does nothing, so a task that starts after the
    // cancellation must not send at all.
    private suspend fun exchange(connection: HttpURLConnection, body: ByteArray, deadlineNanos: Long): RawResponse =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { connection.disconnect() }
            executor.execute {
                if (continuation.isActive) {
                    continuation.resumeWith(runCatching { tagged { execute(connection, body, deadlineNanos) } })
                }
            }
        }

    // StrictMode's detectUntaggedSockets, part of detectAll() from API 26, reports every socket
    // opened without a TrafficStats tag, so a host whose VM policy has penaltyDeath would crash on
    // the first send. The executor's threads are shared, so the thread's own tag is put back.
    private inline fun <T> tagged(block: () -> T): T {
        val previous = TrafficStats.getThreadStatsTag()
        TrafficStats.setThreadStatsTag(TRAFFIC_STATS_TAG)
        try {
            return block()
        } finally {
            TrafficStats.setThreadStatsTag(previous)
        }
    }

    private fun execute(connection: HttpURLConnection, body: ByteArray, deadlineNanos: Long): RawResponse = try {
        connection.outputStream.use { it.write(body) }
        val status = connection.responseCode
        val contentType = connection.contentType.orEmpty()
        val success = status in 200..299
        val stream = if (success) connection.inputStream else connection.errorStream
        val limit = if (success && isProtobuf(contentType)) MAX_RESPONSE_BYTES else MAX_ERROR_BYTES
        // A byte past the limit tells a body that ends there from one cut off.
        val bytes = stream?.use { it.readUpTo(limit + 1, deadlineNanos) } ?: ByteArray(0)
        val isCut = bytes.size > limit
        RawResponse(status, contentType, if (isCut) bytes.copyOf(limit) else bytes, isCut)
    } catch (e: Exception) {
        connection.disconnect()
        throw when (e) {
            is SocketTimeoutException -> TransportException(RpcCode.DEADLINE_EXCEEDED, "request timed out", e)

            is IOException ->
                TransportException(RpcCode.UNAVAILABLE, "network request failed (${e.javaClass.simpleName})", e)

            is SecurityException -> TransportException(RpcCode.UNAVAILABLE, "network access was denied", e)

            else ->
                TransportException(
                    RpcCode.INTERNAL,
                    "HTTP client failed (${e.javaClass.simpleName})",
                    e,
                    isPermanent = true,
                )
        }
    }

    private fun errorFrom(response: RawResponse): TransportException {
        val connectError = parseConnectError(response.body)
        val code = connectError?.first ?: RpcCode.fromHttpStatus(response.status)
        val message = connectError?.second?.takeIf { it.isNotEmpty() } ?: "HTTP ${response.status}"
        return TransportException(code, message)
    }

    private fun parseConnectError(body: ByteArray): Pair<RpcCode?, String>? {
        if (body.isEmpty()) return null
        return try {
            val json = JSONObject(body.decodeToString())
            RpcCode.fromWireName(json.optString("code")) to json.optString("message")
        } catch (e: JSONException) {
            null
        }
    }

    private fun isProtobuf(contentType: String): Boolean =
        contentType.isEmpty() || contentType.contains("proto", ignoreCase = true)

    private class RawResponse(val status: Int, val contentType: String, val body: ByteArray, val isCut: Boolean)

    internal companion object {
        // Packages.kt reads each path's package from these.
        const val BATCH_CREATE_PATH = "/sdk.events.v1.EventsService/BatchCreate"
        const val IDENTIFY_PATH = "/sdk.profiles.v1.ProfilesSDKService/Identify"
        const val HELLO_PATH = "/public.protocol.v1.ProtocolService/CheckCompatibility"
        private const val USER_AGENT = "pug-android/$SDK_VERSION"

        // A BatchCreate answer lists each event the server dropped as invalid with up to 11 violations,
        // which may quote a property key: about a megabyte for a full batch with short keys. A longer
        // answer is cut off, and its batch still counts as delivered; a cut CheckCompatibility answer is retried.
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        // Any other body is at best a Connect error's JSON, and a portal's page comes back on every retry.
        private const val MAX_ERROR_BYTES = 64 * 1024
    }
}

// A body that keeps trickling in is cut off here at the deadline: disconnect() cannot be relied on to
// interrupt the read, since the JDK's waits for the lock the read holds and may then hand the socket
// to its keep-alive cleaner instead of closing it.
private fun InputStream.readUpTo(limit: Int, deadlineNanos: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (out.size() < limit) {
        if (System.nanoTime() - deadlineNanos >= 0) throw SocketTimeoutException("the response outlasted the deadline")
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

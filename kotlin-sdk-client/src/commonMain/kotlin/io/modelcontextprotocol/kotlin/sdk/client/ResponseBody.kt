package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.prepareGet
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.charset
import io.ktor.http.contentType
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.LineEnding
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.readTo
import io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.IOException

internal const val DEFAULT_MAX_REPLY_SIZE: Int = 16 * 1024 * 1024

internal suspend fun HttpResponse.bodyAsTextWithLimit(maxSize: Int): String {
    val body = Buffer()
    val size = bodyAsChannel().readTo(body, limit = maxSize + 1L)
    if (size > maxSize) throw TooLongFrameException(size, maxSize)
    return body.readText(charset() ?: Charsets.UTF_8)
}

internal suspend fun HttpClient.prepareEventStream(
    urlString: String?,
    block: HttpRequestBuilder.() -> Unit,
): HttpStatement = prepareGet {
    urlString?.let { url(it) }
    block()
    accept(ContentType.Text.EventStream)
    headers.append(HttpHeaders.CacheControl, "no-store")
    if (HttpTimeoutCapability in engine.supportedCapabilities) {
        val timeouts = getCapabilityOrNull(HttpTimeoutCapability) ?: HttpTimeoutConfig()
        timeouts.requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        setCapability(HttpTimeoutCapability, timeouts)
    }
}

internal fun HttpResponse.isEventStream(): Boolean = when (status) {
    HttpStatusCode.NoContent -> true
    HttpStatusCode.OK -> contentType()?.match(ContentType.Text.EventStream) ?: true
    else -> false
}

internal fun HttpResponse.serverSentEvents(maxSize: Int): Flow<ServerSentEvent> = flow {
    val channel = bodyAsChannel()
    while (true) {
        val event = channel.readEvent(maxSize) ?: break
        emit(event)
    }
}

private suspend fun ByteReadChannel.readEvent(maxSize: Int): ServerSentEvent? {
    val data = StringBuilder()
    var event: String? = null
    var id: String? = null
    var retry: Long? = null

    while (true) {
        val line = readLineOrNull(maxSize) ?: return null
        if (line.isEmpty()) return ServerSentEvent(data.toString().ifEmpty { null }, event, id, retry)

        val value = line.substringAfter(':', missingDelimiterValue = "").trim()
        when (line.substringBefore(':')) {
            "data" -> data.append(value)
            "event" -> event = value
            "id" -> id = value
            "retry" -> retry = value.toLongOrNull() ?: retry
        }
        if (data.length > maxSize) throw TooLongFrameException(data.length.toLong(), maxSize)
    }
}

private suspend fun ByteReadChannel.readLineOrNull(maxSize: Int): String? = try {
    readLineStrict(maxSize.toLong(), LineEnding.Lenient)
} catch (_: EOFException) {
    null
} catch (_: TooLongLineException) {
    throw TooLongFrameException(maxSize + 1L, maxSize)
}

internal fun Flow<ServerSentEvent>.endOnDisconnect(): Flow<ServerSentEvent> = catch { cause ->
    val timedOut = generateSequence(cause) { it.cause }.any { it is SocketTimeoutException }
    if (timedOut || cause !is IOException || cause is TooLongFrameException) throw cause
}

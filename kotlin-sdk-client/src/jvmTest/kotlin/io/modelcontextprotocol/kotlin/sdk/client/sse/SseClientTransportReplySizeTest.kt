@file:Suppress("DEPRECATION")

package io.modelcontextprotocol.kotlin.sdk.client.sse

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import io.modelcontextprotocol.kotlin.sdk.client.DEFAULT_MAX_REPLY_SIZE
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

private const val URL = "http://localhost/sse"

class SseClientTransportReplySizeTest {

    @Test
    fun `start fails on an oversized event without waiting for its end`() = runTest {
        val transport = transport(sse = oversized(start = "data: "))

        shouldThrow<TooLongFrameException> { transport.start() }
    }

    @Test
    fun `send fails on an oversized error reply without waiting for its end`() = runTest {
        val sse = ByteChannel(autoFlush = true).apply { writeStringUtf8("event: endpoint\ndata: /messages\n\n") }
        val transport = transport(sse)
        transport.start()

        val exception = shouldThrow<McpException> { transport.send(JSONRPCNotification(method = "test")) }

        exception.cause.shouldBeInstanceOf<TooLongFrameException>()
        transport.close()
    }

    private fun transport(sse: ByteReadChannel) = SseClientTransport(
        HttpClient(
            MockEngine { request ->
                if (request.method == HttpMethod.Get) {
                    respond(sse, headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()))
                } else {
                    respond(oversized(), HttpStatusCode.InternalServerError)
                }
            },
        ),
        URL,
    )

    private fun oversized(start: String = ""): ByteReadChannel = CoroutineScope(Dispatchers.Default).writer {
        channel.writeStringUtf8(start + "A".repeat(DEFAULT_MAX_REPLY_SIZE + 1))
        channel.flush()
        awaitCancellation()
    }.channel
}

@file:Suppress("DEPRECATION")

package io.modelcontextprotocol.kotlin.sdk.client.sse

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.SocketTimeoutException
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.modelcontextprotocol.kotlin.sdk.client.RedirectNotFollowedException
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test

private const val SSE_URL = "http://example.com/api/mcp/sse"

class SseClientTransportTest {

    @Test
    fun `absolute path endpoint resolves against origin`() = runTest {
        val post = sendThroughEndpoint(sseUrl = SSE_URL, endpointEvent = "/messages?sessionId=abc")

        post.url.toString() shouldBe "http://example.com/messages?sessionId=abc"
    }

    @Test
    fun `relative path endpoint resolves against the sse directory`() = runTest {
        val post = sendThroughEndpoint(sseUrl = SSE_URL, endpointEvent = "post?sessionId=xyz")

        post.url.toString() shouldBe "http://example.com/api/mcp/post?sessionId=xyz"
    }

    @Test
    fun `query-only endpoint keeps the sse path`() = runTest {
        val post = sendThroughEndpoint(sseUrl = SSE_URL, endpointEvent = "?sessionId=abc")

        post.url.toString() shouldBe "http://example.com/api/mcp/sse?sessionId=abc"
    }

    @Test
    fun `query-only endpoint replaces the sse query`() = runTest {
        val post = sendThroughEndpoint(sseUrl = "$SSE_URL?token=t", endpointEvent = "?sessionId=abc")

        post.url.toString() shouldBe "http://example.com/api/mcp/sse?sessionId=abc"
    }

    @Test
    fun `relative path endpoint drops the sse query`() = runTest {
        val post = sendThroughEndpoint(sseUrl = "$SSE_URL?token=t", endpointEvent = "post?sessionId=xyz")

        post.url.toString() shouldBe "http://example.com/api/mcp/post?sessionId=xyz"
    }

    @Test
    fun `relative path endpoint resolves against a trailing-slash sse url`() = runTest {
        val post = sendThroughEndpoint(sseUrl = "http://example.com/api/mcp/", endpointEvent = "post?sessionId=xyz")

        post.url.toString() shouldBe "http://example.com/api/mcp/post?sessionId=xyz"
    }

    @Test
    fun `full url endpoint without a host is rejected`() = runTest {
        // Ktor fills an empty host with localhost, which would match this SSE origin.
        val exception = startWithRejectedEndpoint(
            sseUrl = "http://localhost/api/mcp/sse",
            endpointEvent = "http://@/messages?sessionId=abc",
        )

        exception.message shouldBe "Endpoint is not a valid URL"
    }

    @Test
    fun `full url endpoint with a different host is rejected without exposing credentials`() = runTest {
        val exception = startWithRejectedEndpoint(
            sseUrl = "http://user:secret@example.com/api/mcp/sse",
            endpointEvent = "http://evil.example.com/messages?sessionId=abc",
        )

        exception.message shouldBe
            "Endpoint origin http://evil.example.com does not match connection origin http://example.com"
    }

    @Test
    fun `full url endpoint with a different port is rejected`() = runTest {
        val exception = startWithRejectedEndpoint(
            sseUrl = SSE_URL,
            endpointEvent = "http://example.com:8080/messages?sessionId=abc",
        )

        exception.message shouldBe
            "Endpoint origin http://example.com:8080 does not match connection origin http://example.com"
    }

    @Test
    fun `full url endpoint with a different scheme is rejected`() = runTest {
        // Same explicit port on both sides, so only the scheme differs
        val exception = startWithRejectedEndpoint(
            sseUrl = "http://example.com:8080/api/mcp/sse",
            endpointEvent = "https://example.com:8080/messages?sessionId=abc",
        )

        exception.message shouldBe
            "Endpoint origin https://example.com:8080 does not match connection origin http://example.com:8080"
    }

    @Test
    fun `full url endpoint with the same origin is used as-is regardless of connection credentials`() = runTest {
        val post = sendThroughEndpoint(
            sseUrl = "http://user:secret@example.com/api/mcp/sse",
            endpointEvent = "http://example.com/messages?sessionId=abc",
        )

        post.url.toString() shouldBe "http://example.com/messages?sessionId=abc"
    }

    @Test
    fun `full url endpoint with an explicit default port is accepted`() = runTest {
        val post = sendThroughEndpoint(sseUrl = SSE_URL, endpointEvent = "http://example.com:80/messages?sessionId=abc")

        post.url.host shouldBe "example.com"
        post.url.port shouldBe 80
    }

    @Test
    fun `full url endpoint host is compared case-insensitively`() = runTest {
        val post = sendThroughEndpoint(sseUrl = SSE_URL, endpointEvent = "http://EXAMPLE.com/messages?sessionId=abc")

        post.url.toString() shouldBe "http://EXAMPLE.com/messages?sessionId=abc"
    }

    @Test
    fun `sse request redirected to a different origin is rejected`() = runTest {
        val engine = CapturingSseClientEngine(
            endpoint = "/messages?sessionId=abc",
            sseRedirectLocation = "http://evil.example.com/sse",
        )

        val exception = shouldThrow<IllegalStateException> { sseTransport(SSE_URL, engine).start() }

        exception.cause.shouldBeInstanceOf<RedirectNotFollowedException>()
        engine.capturedPosts.shouldBeEmpty()
        engine.close()
    }

    @Test
    fun `sse request redirected within the same origin is accepted`() = runTest {
        val post = sendThroughEndpoint(
            sseUrl = SSE_URL,
            endpointEvent = "/messages?sessionId=abc",
            sseRedirectLocation = "http://example.com/v2/sse",
        )

        post.url.toString() shouldBe "http://example.com/messages?sessionId=abc"
    }

    @Test
    fun `relative sse url resolved by the default request is not treated as a redirect`() = runTest {
        val post = sendThroughEndpoint(
            sseUrl = "sse",
            endpointEvent = "/messages?sessionId=abc",
            clientConfig = { defaultRequest { url("http://example.com/api/mcp/") } },
        )

        post.url.toString() shouldBe "http://example.com/messages?sessionId=abc"
    }

    @Test
    fun `onClose callback fires when the SSE stream is disconnected by the server`() = runTest {
        val engine = CapturingSseClientEngine(endpoint = "/messages?sessionId=abc")
        val transport = sseTransport(SSE_URL, engine)
        val closed = CompletableDeferred<Unit>()
        val errors = mutableListOf<Throwable>()
        transport.onClose { closed.complete(Unit) }
        transport.onError { errors += it }

        transport.start()
        engine.disconnectSseStream()

        closed.await()
        errors.shouldBeEmpty()
        transport.close()
        engine.close()
    }

    @Test
    fun `a socket timeout on the SSE stream is reported`() = runTest {
        val engine = CapturingSseClientEngine(endpoint = "/messages?sessionId=abc")
        val transport = sseTransport(SSE_URL, engine)
        val reported = CompletableDeferred<Throwable>()
        transport.onError { reported.complete(it) }
        transport.start()

        engine.disconnectSseStream(SocketTimeoutException(HttpRequestBuilder().build()))

        reported.await().message.orEmpty() shouldContain "Socket timeout"
        transport.close()
        engine.close()
    }

    @Test
    fun `keep-alive comments are not reported as errors`() = runTest {
        val engine = CapturingSseClientEngine(endpoint = "/messages?sessionId=abc")
        val transport = sseTransport(SSE_URL, engine)
        val received = CompletableDeferred<JSONRPCMessage>()
        val errors = mutableListOf<Throwable>()
        transport.onMessage { received.complete(it) }
        transport.onError { errors += it }
        transport.start()

        engine.writeSse(": keep-alive\n\n")
        engine.writeSse("""data: {"jsonrpc":"2.0","method":"test"}""" + "\n\n")

        received.await() shouldBe JSONRPCNotification(method = "test")
        errors.shouldBeEmpty()
        transport.close()
        engine.close()
    }

    @Test
    fun `start fails on a reply that is not an event stream without waiting for its end`() = runTest {
        val engine = MockEngine { respond(ByteChannel(), headers = headersOf(HttpHeaders.ContentType, "text/html")) }

        val exception = shouldThrow<SSEClientException> { SseClientTransport(HttpClient(engine), SSE_URL).start() }

        exception.response?.status shouldBe HttpStatusCode.OK
    }

    @Test
    fun `start fails with SSEClientException when the server is unreachable`() = runTest {
        val engine = MockEngine { throw IOException("Connection refused") }

        val exception = shouldThrow<SSEClientException> { SseClientTransport(HttpClient(engine), SSE_URL).start() }

        exception.message shouldBe "Connection refused"
    }

    private fun sseTransport(
        sseUrl: String,
        engine: CapturingSseClientEngine,
        clientConfig: HttpClientConfig<*>.() -> Unit = {},
    ) = SseClientTransport(
        HttpClient(engine) {
            install(SSE)
            clientConfig()
        },
        sseUrl,
    )

    private suspend fun startWithRejectedEndpoint(sseUrl: String, endpointEvent: String): IllegalArgumentException {
        val engine = CapturingSseClientEngine(endpoint = endpointEvent)
        val transport = sseTransport(sseUrl, engine)
        val errors = mutableListOf<Throwable>()
        transport.onError { errors += it }
        try {
            val exception = shouldThrow<IllegalArgumentException> { transport.start() }
            errors.map { it.message } shouldBe listOf(exception.message)
            engine.capturedPosts.shouldBeEmpty()
            return exception
        } finally {
            transport.close()
            engine.close()
        }
    }

    private suspend fun sendThroughEndpoint(
        sseUrl: String,
        endpointEvent: String,
        sseRedirectLocation: String? = null,
        clientConfig: HttpClientConfig<*>.() -> Unit = {},
    ): HttpRequestData {
        val engine = CapturingSseClientEngine(endpointEvent, sseRedirectLocation)
        val transport = sseTransport(sseUrl, engine, clientConfig)
        try {
            transport.start()
            transport.send(JSONRPCNotification(method = "test"))
            return engine.capturedPosts.single()
        } finally {
            transport.close()
            engine.close()
        }
    }

    private class CapturingSseClientEngine private constructor(
        endpoint: String,
        private val sseRedirectLocation: String?,
        private val capturedPostRequests: MutableList<HttpRequestData>,
    ) : MockSseClientEngine(endpoint, capturedPostRequests::add) {

        constructor(endpoint: String, sseRedirectLocation: String? = null) :
            this(endpoint, sseRedirectLocation, mutableListOf())

        private var redirected = false

        val capturedPosts: List<HttpRequestData>
            get() = capturedPostRequests

        /** Answers the first SSE request with a redirect to [sseRedirectLocation], if it is set. */
        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val location = sseRedirectLocation
            if (location == null || data.method != HttpMethod.Get || redirected) return super.execute(data)
            redirected = true
            return HttpResponseData(
                statusCode = HttpStatusCode.Found,
                requestTime = GMTDate(),
                headers = headersOf(HttpHeaders.Location, location),
                version = HttpProtocolVersion.HTTP_1_1,
                body = ByteReadChannel.Empty,
                callContext = dispatcher + Job(),
            )
        }
    }
}

package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.isSuccess
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

private const val URL = "http://example.com/mcp"
private const val OTHER_ORIGIN_URL = "http://other.example.com/mcp"

class RedirectsTest {

    private val sent = mutableListOf<String>()

    @Test
    fun `a redirect to another port is not sent`() = runTest {
        val client = redirectingClient("http://example.com:8080/mcp")

        shouldThrow<RedirectNotFollowedException> { client.get(URL) { followRedirectsWithinOrigin(client) } }

        sent shouldBe listOf(URL)
    }

    @Test
    fun `a request sent again after a redirect from http to https is not refused`() = runTest {
        val client = redirectingClient("https://example.com/mcp", "https://example.com/mcp/")
        val request = HttpRequestBuilder().apply {
            url(URL)
            followRedirectsWithinOrigin(client)
        }

        repeat(2) { client.request(HttpRequestBuilder().takeFrom(request)) }

        sent shouldBe listOf(URL, "https://example.com/mcp", "https://example.com/mcp/", URL)
    }

    @Test
    fun `a request the app retries on another host is not refused`() = runTest {
        val client = redirectingClient("http://example.com/mcp/") {
            install(HttpRequestRetry) {
                retryIf(maxRetries = 1) { _, response -> response.status.isSuccess() }
                delayMillis { 0 }
                modifyRequest { it.url(OTHER_ORIGIN_URL) }
            }
        }

        client.get(URL) { followRedirectsWithinOrigin(client) }

        sent shouldBe listOf(URL, "http://example.com/mcp/", OTHER_ORIGIN_URL)
    }

    @Test
    fun `a redirect whose target the engine hides is not followed`() = runTest {
        val client = HttpClient(MockEngine { respond("", HttpStatusCode(0, "")) })

        shouldThrow<RedirectNotFollowedException> { client.get(URL) { followRedirectsWithinOrigin(client) } }
    }

    @Test
    fun `websocket handshake redirected to another origin is not sent`() = runTest {
        val client = redirectingClient(OTHER_ORIGIN_URL) { install(WebSockets) }

        shouldThrow<RedirectNotFollowedException> { client.mcpWebSocketTransport("ws://example.com/mcp").start() }

        sent shouldBe listOf("ws://example.com/mcp")
    }

    @Test
    fun `streamable http POST redirected to another origin is not sent`() = runTest {
        val client = redirectingClient(OTHER_ORIGIN_URL) { install(HttpRedirect) { checkHttpMethod = false } }
        val transport = StreamableHttpClientTransport(client, URL)
        transport.start()

        val exception = shouldThrow<McpException> { transport.send(JSONRPCRequest(id = "1", method = "test")) }

        exception.cause.shouldBeInstanceOf<RedirectNotFollowedException>()
        sent shouldBe listOf(URL)
        transport.close()
    }

    private fun redirectingClient(vararg locations: String, config: HttpClientConfig<*>.() -> Unit = {}): HttpClient =
        HttpClient(
            MockEngine { request ->
                val location = locations.getOrNull(sent.size)
                sent += request.url.toString()
                if (location != null) {
                    respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, location))
                } else {
                    respond("")
                }
            },
            config,
        )
}

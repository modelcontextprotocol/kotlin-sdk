package io.modelcontextprotocol.kotlin.sdk.integration

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO

class SubscriptionsListenHttpTest {

    @Test
    fun `a stream delivers changes and leaving it ends the exchange`(): Unit = runBlocking(Dispatchers.IO) {
        withListening { mcpServer, client ->
            val received = withTimeout(5.seconds) {
                client.listen(SubscriptionFilter(toolsListChanged = true)) {
                    mcpServer.addTool("added", "arrives while listening") { CallToolResult(content = emptyList()) }
                    notifications.first()
                }
            }

            received.shouldBeInstanceOf<ToolListChangedNotification>()
            eventually(5.seconds) { mcpServer.sessions.shouldBeEmpty() }
        }
    }

    @Test
    fun `a change a tool handler announces reaches the stream`(): Unit = runBlocking(Dispatchers.IO) {
        withListening { mcpServer, client ->
            mcpServer.addTool("announce", "announces a change") {
                sendToolListChanged()
                CallToolResult(content = emptyList())
            }

            val received = withTimeout(5.seconds) {
                client.listen(SubscriptionFilter(toolsListChanged = true)) {
                    client.callTool("announce", emptyMap())
                    notifications.first()
                }
            }

            received.shouldBeInstanceOf<ToolListChangedNotification>()
        }
    }

    @Test
    fun `closing the server ends the stream gracefully`(): Unit = runBlocking(Dispatchers.IO) {
        withListening { mcpServer, client ->
            val delivered = withTimeout(5.seconds) {
                client.listen(SubscriptionFilter(toolsListChanged = true)) {
                    launch { mcpServer.close() }
                    notifications.toList()
                }
            }

            delivered shouldBe emptyList()
        }
    }

    @Test
    fun `a stream the server drops without its result fails the notifications`(): Unit = runBlocking(Dispatchers.IO) {
        withListening { mcpServer, client ->
            withTimeout(5.seconds) {
                client.listen(SubscriptionFilter(toolsListChanged = true)) {
                    launch { mcpServer.sessions.values.forEach { it.close() } }
                    shouldThrow<McpException> { notifications.collect {} }
                }
            }
        }
    }

    @Test
    fun `a quiet stream outlives the HTTP client's timeouts`(): Unit = runBlocking(Dispatchers.IO) {
        val httpClient = HttpClient(ClientCIO) {
            install(SSE)
            install(HttpTimeout) {
                requestTimeoutMillis = 500
                socketTimeoutMillis = 500
            }
            engine { requestTimeout = 500 }
        }
        withListening(httpClient) { _, client ->
            val stillOpen = client.listen(SubscriptionFilter(toolsListChanged = true)) {
                withTimeoutOrNull(1.5.seconds) { notifications.collect {} } == null
            }

            stillOpen shouldBe true
        }
    }

    @Test
    fun `closing the client frees the server and fails the notifications`(): Unit = runBlocking(Dispatchers.IO) {
        withListening { mcpServer, client ->
            val failure = withTimeout(5.seconds) {
                client.listen(SubscriptionFilter(toolsListChanged = true)) {
                    client.close()
                    eventually(5.seconds) { mcpServer.sessions.shouldBeEmpty() }
                    shouldThrow<McpException> { notifications.collect {} }
                }
            }

            failure.code shouldBe RPCError.ErrorCode.CONNECTION_CLOSED
        }
    }

    private suspend fun CoroutineScope.withListening(
        httpClient: HttpClient = HttpClient(ClientCIO) { install(SSE) },
        block: suspend CoroutineScope.(Server, Client) -> Unit,
    ) {
        val mcpServer = Server(
            Implementation("listen-server", "1.0"),
            ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true))),
        )
        val server: EmbeddedServer<*, *> = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            mcpStatelessStreamableHttp { mcpServer }
        }.start(wait = false)
        val client = Client(
            Implementation("listen-client", "1.0"),
            ClientOptions(versionNegotiation = VersionNegotiationMode.Auto),
        )
        try {
            val port = server.engine.resolvedConnectors().first().port
            client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
            block(mcpServer, client)
        } finally {
            client.close()
            httpClient.close()
            server.stop(1000, 2000)
        }
    }
}

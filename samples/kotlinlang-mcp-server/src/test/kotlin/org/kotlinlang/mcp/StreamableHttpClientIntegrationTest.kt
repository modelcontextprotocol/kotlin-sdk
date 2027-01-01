package org.kotlinlang.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.application.serverConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamableHttpClientIntegrationTest {

    private val externalUrl: String? = System.getenv("MCP_TEST_URL")

    @Test
    fun `real client completes handshake and lists both tools`() = withServer { http, url ->
        // After the handshake the client asks for a GET stream; the server answers 405 and the client carries on.
        val client = http.mcpStreamableHttp(url)

        val tools = client.listTools().tools
        assertEquals(2, tools.size, "expected both tools after a clean handshake")
        assertTrue(tools.any { it.name == "get_kotlinlang_page" })
        assertTrue(tools.any { it.name == "search_kotlinlang" })

        client.close()
    }

    @Test
    fun `real client settles on 2026-07-28 through server discover`() = withServer { http, url ->
        val client = Client(
            clientInfo = Implementation(name = "test-client", version = "1.0"),
            options = ClientOptions(versionNegotiation = VersionNegotiationMode.Auto),
        )

        client.connect(http.mcpStreamableHttpTransport(url))
        assertEquals("2026-07-28", client.protocolVersion)

        val tools = client.listTools().tools
        assertEquals(2, tools.size, "expected both tools without a handshake")

        // No query: the handler answers by itself, so the test stays offline.
        val result = client.callTool("search_kotlinlang", emptyMap())
        assertEquals(true, result.isError)
        assertEquals("Missing required argument: query", (result.content.single() as TextContent).text)

        client.close()
    }

    private fun withServer(block: suspend (http: HttpClient, url: String) -> Unit) = runBlocking {
        val server = if (externalUrl != null) {
            null
        } else {
            embeddedServer(
                Netty,
                serverConfig(
                    applicationEnvironment {
                        config = MapApplicationConfig(
                            "algolia.appId" to "test-app-id",
                            "algolia.apiKey" to "test-api-key",
                            "algolia.indexName" to "test-index",
                        )
                    },
                ) {
                    module { module() }
                },
            ) {
                connector { port = 8097; host = "127.0.0.1" }
            }.also { it.start(wait = false) }
        }

        val http = HttpClient(CIO) { install(SSE) }
        try {
            block(http, externalUrl ?: "http://127.0.0.1:8097/mcp")
        } finally {
            http.close()
            server?.stop(500, 1000)
        }
    }
}

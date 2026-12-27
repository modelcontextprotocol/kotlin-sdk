package io.modelcontextprotocol.sample.parallel

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ParallelToolCallsTest {
    @Test
    fun `single client can call two tools in parallel`() = runBlocking {
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            configureServer()
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().single().port
        val httpClient = HttpClient(CIO) {
            install(SSE)
        }

        try {
            val client = httpClient.mcpStreamableHttp("http://127.0.0.1:$port/mcp")
            try {
                val (alice, bob) = coroutineScope {
                    val first = async { client.callTool("greet", mapOf("name" to "Alice")) }
                    val second = async { client.callTool("greet", mapOf("name" to "Bob")) }
                    first.await() to second.await()
                }

                val aliceText = assertIs<TextContent>(alice.content.single()).text
                val bobText = assertIs<TextContent>(bob.content.single()).text
                assertEquals("Hello, Alice!", aliceText)
                assertEquals("Hello, Bob!", bobText)
            } finally {
                client.close()
            }
        } finally {
            httpClient.close()
            server.stop(500, 1000)
        }
    }
}


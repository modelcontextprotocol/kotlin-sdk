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
import kotlin.system.measureTimeMillis

fun main() = runBlocking {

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
            val tools = client.listTools().tools.map { it.name }.sorted()
            println("Connected to http://127.0.0.1:$port/mcp")
            println("Tools: $tools")

            val sequentialMs = measureTimeMillis {
                val alice = client.callTool("delayed-greet", mapOf("name" to "Alice"))
                val bob = client.callTool("delayed-greet", mapOf("name" to "Bob"))
                println("Sequential Alice: ${(alice.content.single() as TextContent).text}")
                println("Sequential Bob: ${(bob.content.single() as TextContent).text}")
            }

            val parallelMs = measureTimeMillis {
                coroutineScope {
                    val alice = async { client.callTool("delayed-greet", mapOf("name" to "Alice")) }
                    val bob = async { client.callTool("delayed-greet", mapOf("name" to "Bob")) }
                    println("Parallel Alice: ${(alice.await().content.single() as TextContent).text}")
                    println("Parallel Bob: ${(bob.await().content.single() as TextContent).text}")
                }
            }

            println("Sequential took ${sequentialMs}ms")
            println("Parallel took ${parallelMs}ms")
        } finally {
            client.close()
        }
    } finally {
        httpClient.close()
        server.stop(500, 1000)
    }

}

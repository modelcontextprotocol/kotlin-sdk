package io.modelcontextprotocol.sample.parallel

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration.Companion.seconds

fun Application.configureServer() {
    install(ContentNegotiation) {
        json(McpJson)
    }

    mcpStreamableHttp {
        createMcpServer()
    }
}

private fun createMcpServer(): Server {
    val server = Server(
        Implementation(
                name = "parallel-tool-calls-server",
                version = "1.0.0"
            ),
        ServerOptions(capabilities = ServerCapabilities(
            tools = ServerCapabilities.Tools(listChanged = false)
        ))
    )

    server.addTool(
        name = "greet",
        description = "Return a greeting for the given name",
        inputSchema = nameSchema()
    ) { request ->
        val name = request.arguments?.get("name")?.jsonPrimitive?.content ?: "World"
        CallToolResult(content = listOf(TextContent("Hello, $name!")))
    }

    server.addTool(
        name = "delayed-greet",
        description = "Wait briefly, then return a greeting for the given name",
        inputSchema = nameSchema(),
    ) { request ->
        val name = request.arguments?.get("name")?.jsonPrimitive?.content ?: "World"
        delay(1.seconds)
        CallToolResult(content = listOf(TextContent("Hello after delay, $name!")))
    }

    return server
}

private fun nameSchema(): ToolSchema = ToolSchema(
    properties = buildJsonObject {
        putJsonObject("name") {
            put("type", "string")
            put("description", "Name to greet")
        }
    },
    required = listOf("name"),
)

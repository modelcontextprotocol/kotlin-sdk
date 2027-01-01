package io.modelcontextprotocol.kotlin.sdk.conformance

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.SKILLS_EXTENSION_ID
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

fun main() {
    val port = System.getenv("MCP_PORT")?.toIntOrNull() ?: 3001
    embeddedServer(CIO, port = port) {
        mcpStreamableHttp(
            eventStore = InMemoryEventStore(),
        ) {
            createConformanceServer()
        }
        mcpStatelessStreamableHttp(path = "/stateless/mcp") {
            createConformanceServer()
        }
    }.start(wait = true)
}

@OptIn(ExperimentalMcpApi::class)
fun createConformanceServer(): Server = Server(
    serverInfo = Implementation("mcp-kotlin-sdk-conformance", "0.1.0"),
    options = ServerOptions(
        ServerCapabilities(
            tools = ServerCapabilities.Tools(listChanged = true),
            resources = ServerCapabilities.Resources(subscribe = true, listChanged = true),
            prompts = ServerCapabilities.Prompts(listChanged = true),
            logging = ServerCapabilities.Logging,
            completions = ServerCapabilities.Completions,
            extensions = mapOf(SKILLS_EXTENSION_ID to buildJsonObject { put("directoryRead", true) }),
        ),
    ),
) {
    registerConformanceTools()
    registerConformanceResources()
    registerConformancePrompts()
    registerConformanceCompletions()
    registerConformanceSkills()
    registerConformanceInputRequired()
}

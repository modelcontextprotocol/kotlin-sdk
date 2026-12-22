package io.modelcontextprotocol.kotlin.sdk.conformance

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpAiCatalog
import io.modelcontextprotocol.kotlin.sdk.server.mcpServerCard
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.MODERN_PROTOCOL_VERSIONS
import io.modelcontextprotocol.kotlin.sdk.types.SKILLS_EXTENSION_ID
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val implementation = Implementation(
    name = "io.modelcontextprotocol/kotlin-sdk-conformance",
    version = "0.1.0",
    title = "Kotlin SDK Conformance Server",
    description = "Server for MCP Kotlin SDK conformance testing.",
)

private const val STATELESS_PATH = "/stateless/mcp"

@OptIn(ExperimentalMcpApi::class)
fun main() {
    val port = System.getenv("MCP_PORT")?.toIntOrNull() ?: 3001
    embeddedServer(CIO, port = port) {
        mcpStreamableHttp(
            eventStore = InMemoryEventStore(),
        ) {
            createConformanceServer()
        }
        mcpStatelessStreamableHttp(path = STATELESS_PATH) {
            createConformanceServer()
        }
        val endpoint = "http://localhost:$port$STATELESS_PATH"
        routing {
            mcpServerCard(
                "$STATELESS_PATH/server-card",
                ServerCard(
                    name = implementation.name,
                    version = implementation.version,
                    description = requireNotNull(implementation.description),
                    title = implementation.title,
                    remotes = listOf(
                        ServerCard.Remote(
                            ServerCard.Transport.StreamableHttp,
                            endpoint,
                            supportedProtocolVersions = MODERN_PROTOCOL_VERSIONS,
                        ),
                    ),
                ),
            )
            mcpAiCatalog(
                AiCatalog(
                    listOf(
                        AiCatalog.Entry(
                            "urn:air:localhost:mcp:kotlin-sdk-conformance",
                            url = "$endpoint/server-card",
                        ),
                    ),
                ),
            )
        }
    }.start(wait = true)
}

@OptIn(ExperimentalMcpApi::class)
fun createConformanceServer(): Server = Server(
    serverInfo = implementation,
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
}

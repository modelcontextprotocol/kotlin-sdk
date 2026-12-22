@file:OptIn(ExperimentalMcpApi::class)

package io.modelcontextprotocol.kotlin.sdk.conformance

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.conformance.auth.registerAuthScenarios
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.isModernProtocolVersion
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

typealias ScenarioHandler = suspend (serverUrl: String) -> Unit

internal val scenarioHandlers = mutableMapOf<String, ScenarioHandler>()

// ============================================================================
// Main entry point
// ============================================================================

fun main(args: Array<String>) {
    val scenarioName = System.getenv("MCP_CONFORMANCE_SCENARIO")
    val serverUrl = args.lastOrNull()

    // Register all scenario handlers
    registerCoreScenarios()
    registerAuthScenarios()

    if (scenarioName == null || serverUrl == null) {
        logger.error { "Usage: MCP_CONFORMANCE_SCENARIO=<scenario> conformance-client <server-url>" }
        logger.error { "\nThe MCP_CONFORMANCE_SCENARIO env var is set automatically by the conformance runner." }
        logger.error { "\nAvailable scenarios:" }
        for (name in scenarioHandlers.keys.sorted()) {
            logger.error { "  - $name" }
        }
        exitProcess(1)
    }

    val handler = scenarioHandlers[scenarioName]
    if (handler == null) {
        logger.error { "Unknown scenario: $scenarioName" }
        logger.error { "\nAvailable scenarios:" }
        for (name in scenarioHandlers.keys.sorted()) {
            logger.error { "  - $name" }
        }
        exitProcess(1)
    }

    try {
        runBlocking {
            handler(serverUrl)
        }
        exitProcess(0)
    } catch (e: Exception) {
        logger.error(e) { "Error: ${e.message}" }
        exitProcess(1)
    }
}

// ============================================================================
// Shared helpers
// ============================================================================

private fun createHttpClient(): HttpClient = HttpClient(CIO) {
    install(SSE)
    install(HttpTimeout) {
        requestTimeoutMillis = 30.seconds.inWholeMilliseconds
    }
}

internal fun isModernRun(): Boolean =
    System.getenv("MCP_CONFORMANCE_PROTOCOL_VERSION")?.let(::isModernProtocolVersion) == true

internal fun versionNegotiationForRun(): VersionNegotiationMode =
    if (isModernRun()) VersionNegotiationMode.Auto else VersionNegotiationMode.Legacy

private fun scenarioClient(
    name: String = "test-client",
    capabilities: ClientCapabilities = ClientCapabilities(),
    versionNegotiation: VersionNegotiationMode = versionNegotiationForRun(),
): Client = Client(
    clientInfo = Implementation(name, "1.0.0"),
    options = ClientOptions(capabilities = capabilities, versionNegotiation = versionNegotiation),
)

private suspend fun Client.runAgainst(serverUrl: String, block: suspend Client.() -> Unit = {}) {
    createHttpClient().use { httpClient ->
        connect(StreamableHttpClientTransport(httpClient, serverUrl))
        block()
        close()
    }
}

private suspend fun Client.callToolNamed(name: String, arguments: JsonObject = EmptyJsonObject) =
    callTool(CallToolRequest(CallToolRequestParams(name = name, arguments = arguments)))

private suspend fun tolerateRefusal(what: String, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.debug(e) { "$what refused: ${e.message}" }
    }
}

// ============================================================================
// Basic scenarios (initialize, tools_call)
// ============================================================================

private suspend fun runBasicClient(serverUrl: String) {
    scenarioClient().runAgainst(serverUrl)
}

private suspend fun runToolsCallClient(serverUrl: String) {
    scenarioClient().runAgainst(serverUrl) {
        if (listTools().tools.any { it.name == "add_numbers" }) {
            callToolNamed(
                "add_numbers",
                buildJsonObject {
                    put("a", 5)
                    put("b", 3)
                },
            )
        }
    }
}

// ============================================================================
// Elicitation defaults scenario
// ============================================================================

private suspend fun runElicitationDefaultsClient(serverUrl: String) {
    val client = scenarioClient(
        name = "elicitation-defaults-test-client",
        capabilities = ClientCapabilities(elicitation = ClientCapabilities.elicitation),
    )

    // Register elicitation handler that returns empty content — SDK should fill in defaults
    client.setElicitationHandler { _ ->
        ElicitResult(
            action = ElicitResult.Action.Accept,
            content = JsonObject(emptyMap()),
        )
    }

    client.runAgainst(serverUrl) {
        val testTool = listTools().tools.find { it.name == "test_client_elicitation_defaults" }
            ?: error("Test tool not found: test_client_elicitation_defaults")
        callToolNamed(testTool.name)
    }
}

// ============================================================================
// SSE retry scenario
// ============================================================================

private suspend fun runSSERetryClient(serverUrl: String) {
    scenarioClient(name = "sse-retry-test-client").runAgainst(serverUrl) {
        listTools()
        callToolNamed("test_reconnection")
    }
}

// ============================================================================
// SEP-2575 request metadata scenario
// ============================================================================

private suspend fun runRequestMetadataClient(serverUrl: String) {
    scenarioClient(
        capabilities = ClientCapabilities(
            roots = ClientCapabilities.Roots(listChanged = true),
            sampling = ClientCapabilities.sampling,
            elicitation = ClientCapabilities.elicitation,
        ),
        versionNegotiation = VersionNegotiationMode.Auto,
    ).runAgainst(serverUrl)
}

// ============================================================================
// SEP-2243 HTTP header scenarios
// ============================================================================

private suspend fun runHttpStandardHeadersClient(serverUrl: String) {
    scenarioClient(versionNegotiation = VersionNegotiationMode.Auto).runAgainst(serverUrl) {
        listTools().tools.firstOrNull()?.let { callToolNamed(it.name) }
        listResources().resources.firstOrNull()?.let { resource ->
            readResource(ReadResourceRequest(ReadResourceRequestParams(resource.uri)))
        }
        listPrompts().prompts.firstOrNull()?.let { prompt ->
            getPrompt(GetPromptRequest(GetPromptRequestParams(prompt.name, emptyMap())))
        }
    }
}

private suspend fun runHttpCustomHeadersClient(serverUrl: String) {
    scenarioClient(versionNegotiation = VersionNegotiationMode.Auto).runAgainst(serverUrl) {
        // x-mcp-header annotations come from tools/list.
        listTools()
        for ((name, arguments) in toolCallsFromContext()) {
            callToolNamed(name, arguments)
        }
    }
}

private suspend fun runHttpInvalidToolHeadersClient(serverUrl: String) {
    scenarioClient(versionNegotiation = VersionNegotiationMode.Auto).runAgainst(serverUrl) {
        for (tool in listTools().tools) {
            tolerateRefusal("tools/call ${tool.name}") {
                callToolNamed(tool.name, buildJsonObject { put("region", "us-west1") })
            }
        }
    }
}

private fun toolCallsFromContext(): List<Pair<String, JsonObject>> {
    val context = System.getenv("MCP_CONFORMANCE_CONTEXT") ?: return emptyList()
    val toolCalls = McpJson.parseToJsonElement(context).jsonObject["toolCalls"] ?: return emptyList()
    return toolCalls.jsonArray.map { call ->
        val obj = call.jsonObject
        val name = obj.getValue("name").jsonPrimitive.content
        name to (obj["arguments"]?.jsonObject ?: EmptyJsonObject)
    }
}

// ============================================================================
// SEP-2106 JSON Schema scenarios
// ============================================================================

private suspend fun runJsonSchemaRefNoDerefClient(serverUrl: String) {
    scenarioClient(name = "json-schema-ref-no-deref-client").runAgainst(serverUrl) {
        listTools()
    }
}

private suspend fun runJsonSchemaPreservationClient(serverUrl: String) {
    scenarioClient(name = "json-schema-2020-12-preservation-client").runAgainst(serverUrl) {
        val focal = listTools().tools.find { it.name == "json_schema_2020_12_tool" }
            ?: error("Tool 'json_schema_2020_12_tool' not advertised by the server")
        callToolNamed(
            "json_schema_echo",
            buildJsonObject { put("schema", McpJson.encodeToJsonElement(focal.inputSchema)) },
        )
    }
}

// ============================================================================
// SEP-2322 multi round-trip client scenario
// ============================================================================

private suspend fun runRequestStateClient(serverUrl: String) {
    val client = scenarioClient(
        capabilities = ClientCapabilities(elicitation = ClientCapabilities.elicitation),
        versionNegotiation = VersionNegotiationMode.Auto,
    )
    client.setElicitationHandler { _ ->
        ElicitResult(action = ElicitResult.Action.Accept, content = buildJsonObject { put("confirmed", true) })
    }
    client.runAgainst(serverUrl) {
        for (tool in listOf("test_mrtr_echo_state", "test_mrtr_no_state", "test_mrtr_unrelated")) {
            callToolNamed(tool)
        }
        tolerateRefusal("tools/call test_mrtr_no_result_type") { callToolNamed("test_mrtr_no_result_type") }
    }
}

// ============================================================================
// Register core scenarios
// ============================================================================

private fun registerCoreScenarios() {
    scenarioHandlers["initialize"] = ::runBasicClient
    scenarioHandlers["tools_call"] = ::runToolsCallClient
    scenarioHandlers["elicitation-sep1034-client-defaults"] = ::runElicitationDefaultsClient
    scenarioHandlers["sse-retry"] = ::runSSERetryClient
    scenarioHandlers["request-metadata"] = ::runRequestMetadataClient
    scenarioHandlers["http-standard-headers"] = ::runHttpStandardHeadersClient
    scenarioHandlers["http-custom-headers"] = ::runHttpCustomHeadersClient
    scenarioHandlers["http-invalid-tool-headers"] = ::runHttpInvalidToolHeadersClient
    scenarioHandlers["json-schema-ref-no-deref"] = ::runJsonSchemaRefNoDerefClient
    scenarioHandlers["json-schema-2020-12-preservation"] = ::runJsonSchemaPreservationClient
    scenarioHandlers["sep-2322-client-request-state"] = ::runRequestStateClient
}

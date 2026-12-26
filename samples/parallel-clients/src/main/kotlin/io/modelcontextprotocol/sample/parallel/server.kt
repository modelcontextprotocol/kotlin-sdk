package io.modelcontextprotocol.sample.parallel

import io.ktor.server.application.Application
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.shared.currentRequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration.Companion.milliseconds

const val NOTIFICATION_TOOL = "start-notification-stream"
const val NOTIFICATION_COUNT = 3
private val NOTIFICATION_INTERVAL = 100.milliseconds

/** Serves the demo MCP server over Streamable HTTP at `/mcp`. Every client session gets its own [Server]. */
fun Application.configureServer() {
    mcpStreamableHttp {
        createMcpServer()
    }
}

private fun createMcpServer(): Server {
    val server = Server(
        Implementation(
            name = "parallel-clients-demo-server",
            version = "1.0.0",
        ),
        ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(),
                logging = ServerCapabilities.Logging,
            ),
        ),
    )

    // Tool: start-notification-stream (sends a few logging notifications to its caller, then a result)
    server.addTool(
        name = NOTIFICATION_TOOL,
        description = "Sends $NOTIFICATION_COUNT logging notifications to the caller, then returns",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("caller") {
                    put("type", "string")
                    put("description", "Name of the calling client, repeated in every notification")
                }
            },
            required = listOf("caller"),
        ),
    ) { request ->
        val caller = request.arguments?.get("caller")?.jsonPrimitive?.content
            ?: return@addTool CallToolResult(
                content = listOf(TextContent("Missing required argument: caller")),
                isError = true,
            )
        // relatedRequestId ties a notification to the tool call that caused it. mcpStreamableHttp
        // answers a POST with plain JSON, so the notification still reaches the client on the
        // session's standalone SSE stream (the GET the client opens after initialization) and
        // not together with the result.
        val requestId = currentRequestHandlerExtra()?.requestId

        repeat(NOTIFICATION_COUNT) { index ->
            // Stands in for a step of real work. The first delay also gives the client time to open
            // its GET stream: a message sent before that stream exists is dropped without a trace
            // (https://github.com/modelcontextprotocol/kotlin-sdk/issues/1262).
            delay(NOTIFICATION_INTERVAL)
            notification(
                LoggingMessageNotification(
                    LoggingMessageNotificationParams(
                        level = LoggingLevel.Info,
                        data = JsonPrimitive("[$caller] notification ${index + 1} of $NOTIFICATION_COUNT"),
                    ),
                ),
                relatedRequestId = requestId,
            )
        }

        CallToolResult(content = listOf(TextContent("[$caller] done, sent $NOTIFICATION_COUNT notifications")))
    }

    return server
}

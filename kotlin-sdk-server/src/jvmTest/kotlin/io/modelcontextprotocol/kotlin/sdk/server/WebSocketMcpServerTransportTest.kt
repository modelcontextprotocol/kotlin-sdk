package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.string.shouldContain
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import io.modelcontextprotocol.kotlin.sdk.shared.currentRequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import kotlin.test.Test
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

class WebSocketMcpServerTransportTest {

    @Test
    fun `a handler sees the principal of its connection`() = testApplication {
        val server = Server(
            serverInfo = Implementation(name = "test-server", version = "1.0.0"),
            options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
        ) {
            addTool(name = "whoami", description = "Names the caller") {
                val caller = currentRequestHandlerExtra()?.principal as? UserIdPrincipal
                CallToolResult(content = listOf(TextContent("caller=${caller?.name}")))
            }
        }
        application {
            install(WebSockets)
            install(Authentication) { bearer { authenticate { UserIdPrincipal(it.token) } } }
            routing {
                authenticate { mcpWebSocket("/ws", block = { server }) }
            }
        }
        val client = createClient { install(ClientWebSockets) }

        client.webSocket("/ws", request = {
            bearerAuth("alice")
            header(HttpHeaders.SecWebSocketProtocol, MCP_SUBPROTOCOL)
        }) {
            val whoami = CallToolRequest(CallToolRequestParams(name = "whoami")).toJSON()
            send(Frame.Text(McpJson.encodeToString<JSONRPCMessage>(whoami)))
            (incoming.receive() as Frame.Text).readText() shouldContain "caller=alice"
        }
    }
}

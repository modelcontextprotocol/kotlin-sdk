package io.modelcontextprotocol.kotlin.sdk.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.server.auth.principal
import io.ktor.server.websocket.WebSocketServerSession
import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import io.modelcontextprotocol.kotlin.sdk.shared.RequestPrincipal
import io.modelcontextprotocol.kotlin.sdk.shared.WebSocketMcpTransport
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import kotlinx.coroutines.withContext

private val logger = KotlinLogging.logger {}

/**
 * Server-side implementation of the MCP (Model Context Protocol) transport over WebSocket.
 *
 * @property session The WebSocket server session used for communication.
 */
public class WebSocketMcpServerTransport(override val session: WebSocketServerSession) : WebSocketMcpTransport() {
    override suspend fun initializeSession() {
        logger.debug { "Checking session headers" }
        val subprotocol = session.call.request.headers[HttpHeaders.SecWebSocketProtocol]
        if (subprotocol != MCP_SUBPROTOCOL) {
            error("Invalid subprotocol: $subprotocol, expected $MCP_SUBPROTOCOL")
        }
    }

    @OptIn(InternalMcpApi::class)
    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        super.onMessage { message ->
            withContext(RequestPrincipal(message, session.call.principal<Any>())) { block(message) }
        }
    }
}

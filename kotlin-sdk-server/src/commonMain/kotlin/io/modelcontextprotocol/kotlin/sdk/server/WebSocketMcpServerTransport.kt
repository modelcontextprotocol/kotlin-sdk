package io.modelcontextprotocol.kotlin.sdk.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.server.websocket.WebSocketServerSession
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import io.modelcontextprotocol.kotlin.sdk.shared.WebSocketMcpTransport

private val logger = KotlinLogging.logger {}

/**
 * Server-side implementation of the MCP (Model Context Protocol) transport over WebSocket.
 *
 * Does not check the `Host` and `Origin` headers; [mcpWebSocket] does. On your own route, install
 * [DnsRebindingProtection] and set its `allowedOrigins`.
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
}

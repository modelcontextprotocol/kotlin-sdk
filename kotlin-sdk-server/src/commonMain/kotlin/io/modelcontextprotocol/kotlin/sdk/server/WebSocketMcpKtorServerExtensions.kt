package io.modelcontextprotocol.kotlin.sdk.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.CancellationException
import io.ktor.utils.io.KtorDsl
import io.modelcontextprotocol.kotlin.sdk.LIB_VERSION
import io.modelcontextprotocol.kotlin.sdk.shared.IMPLEMENTATION_NAME
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.job

private val logger = KotlinLogging.logger {}

// Ktor's default maxFrameSize does not limit inbound messages at all.
private const val DEFAULT_MAX_FRAME_SIZE: Long = 16L * 1024 * 1024

private const val DEFAULT_FRAME_QUEUE_CAPACITY: Int = 16

/**
 * Configures the Ktor Application to handle Model Context Protocol (MCP) over WebSocket.
 *
 * Set `channels` when installing the `WebSockets` plugin: by default Ktor does not limit the frame queues.
 * Set `maxFrameSize` when installing the `WebSockets` plugin: by default Ktor does not limit inbound messages.
 *
 * @param enableDnsRebindingProtection whether to install [DnsRebindingProtection] on this route. Defaults to `true`.
 * @param allowedHosts hostnames allowed in the `Host` header. Defaults to `localhost`, `127.0.0.1`, `[::1]`.
 * @param allowedOrigins origins allowed in the `Origin` header, compared by hostname only.
 *      Requests without an `Origin` header are allowed. When `null`, the `Origin` is checked against [allowedHosts].
 */
@KtorDsl
public fun Route.mcpWebSocket(
    enableDnsRebindingProtection: Boolean = true,
    allowedHosts: List<String>? = null,
    allowedOrigins: List<String>? = null,
    block: () -> Server,
) {
    webSocket {
        mcpWebSocketEndpoint(block)
    }.installDnsRebindingProtection(
        enabled = enableDnsRebindingProtection,
        hosts = allowedHosts,
        origins = allowedOrigins ?: allowedHosts?.map { "http://$it" },
    )
}

/**
 * Configures the Ktor Application to handle Model Context Protocol (MCP) over WebSocket.
 *
 * Set `channels` when installing the `WebSockets` plugin: by default Ktor does not limit the frame queues.
 * Set `maxFrameSize` when installing the `WebSockets` plugin: by default Ktor does not limit inbound messages.
 *
 * @param enableDnsRebindingProtection whether to install [DnsRebindingProtection] on this route. Defaults to `true`.
 * @param allowedHosts hostnames allowed in the `Host` header. Defaults to `localhost`, `127.0.0.1`, `[::1]`.
 * @param allowedOrigins origins allowed in the `Origin` header, compared by hostname only.
 *      Requests without an `Origin` header are allowed. When `null`, the `Origin` is checked against [allowedHosts].
 */
@KtorDsl
public fun Route.mcpWebSocket(
    path: String,
    enableDnsRebindingProtection: Boolean = true,
    allowedHosts: List<String>? = null,
    allowedOrigins: List<String>? = null,
    block: () -> Server,
) {
    route(path, HttpMethod.Get) {
        mcpWebSocket(enableDnsRebindingProtection, allowedHosts, allowedOrigins, block)
    }
}

/**
 * Configures the Ktor Application to handle Model Context Protocol (MCP) over WebSocket.
 *
 * Installs the `WebSockets` plugin with inbound messages limited to 16 MiB.
 *
 * @param enableDnsRebindingProtection whether to install [DnsRebindingProtection] on this route. Defaults to `true`.
 * @param allowedHosts hostnames allowed in the `Host` header. Defaults to `localhost`, `127.0.0.1`, `[::1]`.
 * @param allowedOrigins origins allowed in the `Origin` header, compared by hostname only.
 *      Requests without an `Origin` header are allowed. When `null`, the `Origin` is checked against [allowedHosts].
 */
@KtorDsl
public fun Application.mcpWebSocket(
    enableDnsRebindingProtection: Boolean = true,
    allowedHosts: List<String>? = null,
    allowedOrigins: List<String>? = null,
    block: () -> Server,
) {
    install(WebSockets) {
        maxFrameSize = DEFAULT_MAX_FRAME_SIZE
        channels {
            incoming = bounded(DEFAULT_FRAME_QUEUE_CAPACITY)
            outgoing = bounded(DEFAULT_FRAME_QUEUE_CAPACITY)
        }
    }

    routing {
        mcpWebSocket(enableDnsRebindingProtection, allowedHosts, allowedOrigins, block)
    }
}

/**
 * Configures the Ktor Application to handle Model Context Protocol (MCP) over WebSocket at the specified path.
 *
 * Installs the `WebSockets` plugin with inbound messages limited to 16 MiB.
 *
 * @param enableDnsRebindingProtection whether to install [DnsRebindingProtection] on this route. Defaults to `true`.
 * @param allowedHosts hostnames allowed in the `Host` header. Defaults to `localhost`, `127.0.0.1`, `[::1]`.
 * @param allowedOrigins origins allowed in the `Origin` header, compared by hostname only.
 *      Requests without an `Origin` header are allowed. When `null`, the `Origin` is checked against [allowedHosts].
 */
@KtorDsl
public fun Application.mcpWebSocket(
    path: String,
    enableDnsRebindingProtection: Boolean = true,
    allowedHosts: List<String>? = null,
    allowedOrigins: List<String>? = null,
    block: () -> Server,
) {
    install(WebSockets) {
        maxFrameSize = DEFAULT_MAX_FRAME_SIZE
        channels {
            incoming = bounded(DEFAULT_FRAME_QUEUE_CAPACITY)
            outgoing = bounded(DEFAULT_FRAME_QUEUE_CAPACITY)
        }
    }

    routing {
        mcpWebSocket(path, enableDnsRebindingProtection, allowedHosts, allowedOrigins, block)
    }
}

internal suspend fun WebSocketServerSession.mcpWebSocketEndpoint(block: () -> Server) {
    logger.info { "Ktor Server establishing new connection" }
    val transport = createMcpTransport(this)
    val server = block()
    var session: ServerSession? = null
    try {
        session = server.createSession(transport)
        this.coroutineContext.job.join()
    } catch (_: CancellationException) {
        session?.close()
    }
}

private fun createMcpTransport(webSocketSession: WebSocketServerSession): WebSocketMcpServerTransport =
    WebSocketMcpServerTransport(webSocketSession)

/**
 * Registers a WebSocket route that establishes an MCP (Model Context Protocol) server session.
 *
 * @param options Optional server configuration settings for the MCP server.
 * @param handler A suspend function that defines the server's behavior.
 */
@Deprecated(
    "Use mcpWebSocket with a lambda that returns a Server instance instead",
    ReplaceWith(""),
    DeprecationLevel.WARNING,
)
public fun Route.mcpWebSocket(options: ServerOptions? = null, handler: suspend Server.() -> Unit = {}) {
    webSocket {
        createMcpServer(this, options, handler)
    }.installDnsRebindingProtection()
}

/**
 * Registers a WebSocket route at the specified [path] that establishes an MCP server session.
 *
 * @param path The URL path at which to register the WebSocket route.
 * @param options Optional server configuration settings for the MCP server.
 * @param handler A suspend function that defines the server's behavior.
 */
@Deprecated(
    "Use mcpWebSocket with a path and a lambda that returns a Server instance instead",
    ReplaceWith(""),
    DeprecationLevel.WARNING,
)
@Suppress("DEPRECATION")
public fun Route.mcpWebSocket(path: String, options: ServerOptions? = null, handler: suspend Server.() -> Unit = {}) {
    route(path, HttpMethod.Get) {
        mcpWebSocket(options, handler)
    }
}

/**
 * Registers a WebSocket route that creates an MCP server transport layer.
 *
 * @param handler A suspend function that defines the behavior of the transport layer.
 */
@Deprecated(
    "Use mcpWebSocket with a lambda that returns a Server instance instead",
    ReplaceWith(""),
    DeprecationLevel.WARNING,
)
public fun Route.mcpWebSocketTransport(handler: suspend WebSocketMcpServerTransport.() -> Unit = {}) {
    webSocket {
        val transport = createMcpTransport(this)
        transport.start()
        handler(transport)
        transport.close()
    }.installDnsRebindingProtection()
}

/**
 * Registers a WebSocket route at the specified [path] that creates an MCP server transport layer.
 *
 * @param path The URL path at which to register the WebSocket route.
 * @param handler A suspend function that defines the behavior of the transport layer.
 */
@Deprecated(
    "Use mcpWebSocket with a path and a lambda that returns a Server instance instead",
    ReplaceWith("Routing.mcpWebSocket"),
    DeprecationLevel.WARNING,
)
@Suppress("DEPRECATION")
public fun Route.mcpWebSocketTransport(path: String, handler: suspend WebSocketMcpServerTransport.() -> Unit = {}) {
    route(path, HttpMethod.Get) {
        mcpWebSocketTransport(handler)
    }
}

private suspend fun createMcpServer(
    session: WebSocketServerSession,
    options: ServerOptions?,
    handler: suspend Server.() -> Unit,
) {
    val transport = createMcpTransport(session)

    val server = Server(
        serverInfo = Implementation(
            name = IMPLEMENTATION_NAME,
            version = LIB_VERSION,
        ),
        options = options ?: ServerOptions(
            capabilities = ServerCapabilities(
                prompts = ServerCapabilities.Prompts(listChanged = null),
                resources = ServerCapabilities.Resources(subscribe = null, listChanged = null),
                tools = ServerCapabilities.Tools(listChanged = null),
            ),
        ),
    )

    server.createSession(transport)
    handler(server)
    server.close()
}

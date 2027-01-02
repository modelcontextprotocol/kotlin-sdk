package io.modelcontextprotocol.kotlin.sdk.integration

import io.kotest.matchers.shouldBe
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpWebSocket
import io.modelcontextprotocol.kotlin.sdk.server.mcpWebSocketTransport
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.test.utils.actualPort
import io.modelcontextprotocol.kotlin.test.utils.runIntegrationTest
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.net.Socket
import io.ktor.server.cio.CIO as ServerCIO

class WebSocketDnsRebindingIntegrationTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    fun `WebSocket route rejects a foreign Origin before the upgrade`(register: Application.() -> Unit, path: String) =
        withServer(register) { port ->
            handshakeStatus(port, path, origin = "http://evil.com") shouldBe 403
        }

    @Test
    fun `mcpWebSocket with custom allowedHosts checks Origin against them`() =
        withServer({ mcpWebSocket(allowedHosts = listOf("myapp.com")) { testServer() } }) { port ->
            handshakeStatus(port, host = "myapp.com", origin = "http://evil.com") shouldBe 403
            handshakeStatus(port, host = "myapp.com", origin = "https://myapp.com") shouldBe 101
        }

    @Test
    fun `mcpWebSocket with custom allowedOrigins checks Origin against them instead of allowedHosts`() = withServer({
        mcpWebSocket("/ws", allowedHosts = listOf("api.myapp.com"), allowedOrigins = listOf("https://myapp.com")) {
            testServer()
        }
    }) { port ->
        handshakeStatus(port, "/ws", host = "api.myapp.com", origin = "https://api.myapp.com") shouldBe 403
        handshakeStatus(port, "/ws", host = "api.myapp.com", origin = "https://myapp.com") shouldBe 101
    }

    @Test
    fun `mcpWebSocket with DNS protection disabled allows any Host and Origin`() =
        withServer({ mcpWebSocket(enableDnsRebindingProtection = false) { testServer() } }) { port ->
            handshakeStatus(port, host = "evil.com", origin = "http://evil.com") shouldBe 101
        }

    private fun withServer(register: Application.() -> Unit, block: (port: Int) -> Unit): Unit = runIntegrationTest {
        val engine = embeddedServer(ServerCIO, host = HOST, port = 0) { register() }.startSuspend(wait = false)
        try {
            block(engine.actualPort())
        } finally {
            engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }

    private fun handshakeStatus(
        port: Int,
        path: String = "/",
        host: String = "$HOST:$port",
        origin: String? = null,
    ): Int = Socket(HOST, port).use { socket ->
        socket.soTimeout = 5_000
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $host\r\n")
            append("Connection: Upgrade\r\n")
            append("Upgrade: websocket\r\n")
            append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Sec-WebSocket-Protocol: $MCP_SUBPROTOCOL\r\n")
            origin?.let { append("Origin: $it\r\n") }
            append("\r\n")
        }
        socket.getOutputStream().write(request.toByteArray())
        socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
    }

    companion object {
        private const val HOST = "127.0.0.1"

        private fun testServer() = Server(Implementation("test-server", "1.0.0"), ServerOptions(ServerCapabilities()))

        @JvmStatic
        @Suppress("DEPRECATION")
        fun routes(): List<Arguments> {
            fun app(name: String, path: String, register: Application.() -> Unit) =
                Arguments.of(Named.of(name, register), path)

            fun routed(name: String, path: String, register: Route.() -> Unit) = app(name, path) {
                install(WebSockets)
                routing(register)
            }

            return listOf(
                app("Application.mcpWebSocket", "/") { mcpWebSocket { testServer() } },
                app("Application.mcpWebSocket(path)", "/ws") { mcpWebSocket("/ws") { testServer() } },
                routed("Route.mcpWebSocket", "/") { mcpWebSocket(block = { testServer() }) },
                routed("Route.mcpWebSocket(path)", "/ws") { mcpWebSocket("/ws", block = { testServer() }) },
                routed("deprecated Route.mcpWebSocket", "/") { mcpWebSocket(options = null) },
                routed("deprecated Route.mcpWebSocket(path)", "/ws") { mcpWebSocket("/ws", options = null) },
                routed("deprecated Route.mcpWebSocketTransport", "/") { mcpWebSocketTransport() },
                routed("deprecated Route.mcpWebSocketTransport(path)", "/ws") { mcpWebSocketTransport("/ws") },
            )
        }
    }
}

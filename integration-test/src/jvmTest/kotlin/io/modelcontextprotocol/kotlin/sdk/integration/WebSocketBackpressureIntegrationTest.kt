package io.modelcontextprotocol.kotlin.sdk.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.cio.webSocketRawSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.embeddedServer
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameType
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpWebSocket
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.test.utils.actualPort
import io.modelcontextprotocol.kotlin.test.utils.runIntegrationTest
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

class WebSocketBackpressureIntegrationTest {

    @Test
    fun `server stops reading until the client reads the replies`() = runIntegrationTest(timeout = 30.seconds) {
        val server = Server(Implementation("test-server", "1.0.0"), ServerOptions(ServerCapabilities()))
        val engine = embeddedServer(ServerCIO, host = HOST, port = 0) { mcpWebSocket { server } }
            .startSuspend(wait = false)
        val httpClient = HttpClient(ClientCIO) {
            install(WebSockets) {
                channels {
                    incoming = bounded(16)
                    outgoing = bounded(16)
                }
            }
        }
        try {
            val peer = httpClient.webSocketRawSession(host = HOST, port = engine.actualPort()) {
                header(HttpHeaders.SecWebSocketProtocol, MCP_SUBPROTOCOL)
            }
            val ping = Frame.Ping(ByteArray(125))
            var sent = 0

            shouldThrow<TimeoutCancellationException> {
                repeat(500_000) {
                    withTimeout(1.seconds) { peer.outgoing.send(ping) }
                    sent++
                }
            }

            repeat(sent) { peer.incoming.receive().frameType shouldBe FrameType.PONG }
        } finally {
            httpClient.close()
            engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
            server.close()
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
    }
}

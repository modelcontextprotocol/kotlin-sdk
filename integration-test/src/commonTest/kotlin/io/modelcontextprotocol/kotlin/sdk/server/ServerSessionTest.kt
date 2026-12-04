package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.InMemoryTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ServerSessionTest {

    private val server = Server(
        Implementation(name = "test server", version = "1.0"),
        ServerOptions(capabilities = ServerCapabilities()),
    )

    @Test
    fun `toString should show session id and both implementations once initialized`() = runTest {
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        val session = server.createSession(serverTransport)
        val client = Client(Implementation(name = "test client", version = "1.0"))
        client.connect(clientTransport)

        session.toString() shouldBe
            "ServerSession(sessionId=${session.sessionId}, serverInfo=test server@1.0, " +
            "clientInfo=test client@1.0, connected=true)"

        client.close()
    }

    @Test
    fun `toString should use the subclass name`() {
        class CustomSession :
            ServerSession(
                serverInfo = Implementation(name = "test server", version = "1.0"),
                options = ServerOptions(capabilities = ServerCapabilities()),
                instructions = null,
            )

        CustomSession().toString() shouldStartWith "CustomSession("
    }

    @Test
    fun `toString should show disconnected after the client closes`() = runTest {
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        val session = server.createSession(serverTransport)
        val client = Client(Implementation(name = "test client", version = "1.0"))
        client.connect(clientTransport)

        client.close()

        session.toString() shouldBe
            "ServerSession(sessionId=${session.sessionId}, serverInfo=test server@1.0, " +
            "clientInfo=test client@1.0, connected=false)"
    }
}

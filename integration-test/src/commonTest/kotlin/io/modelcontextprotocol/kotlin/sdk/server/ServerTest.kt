package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.InMemoryTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ServerTest {

    private fun newServer() = Server(
        Implementation(name = "test server", version = "1.0"),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
    )

    private suspend fun connect(server: Server): Client {
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        server.createSession(serverTransport)
        return Client(Implementation(name = "test client", version = "1.0")).apply { connect(clientTransport) }
    }

    @Test
    fun `toString should show server info without feature counts`() {
        val server = newServer()
        server.addTool(name = "echo", description = "Echoes input") { CallToolResult(emptyList()) }

        server.toString() shouldBe "Server(serverInfo=test server@1.0, sessions=0)"
    }

    @Test
    fun `toString should use the subclass name`() {
        class CustomServer :
            Server(
                Implementation(name = "test server", version = "1.0"),
                ServerOptions(capabilities = ServerCapabilities()),
            )

        CustomServer().toString() shouldStartWith "CustomServer("
    }

    @Test
    fun `toString should count connected sessions`() = runTest {
        val server = newServer()
        val client = connect(server)

        server.toString() shouldBe "Server(serverInfo=test server@1.0, sessions=1)"

        client.close()
    }

    @Test
    fun `toString should drop sessions once they close`() = runTest {
        val server = newServer()
        val client = connect(server)

        client.close()

        server.toString() shouldBe "Server(serverInfo=test server@1.0, sessions=0)"
    }
}

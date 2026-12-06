package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ServerToStringTest {

    private fun newServer() = Server(
        Implementation("test-server", "1.0.0"),
        ServerOptions(capabilities = ServerCapabilities()),
    )

    @Test
    fun `server toString shows its name, version and session count`() = runTest {
        val server = newServer()
        server.toString() shouldBe "Server(name=test-server, version=1.0.0, sessions=0)"

        server.createSession(NoOpTransport())

        server.toString() shouldBe "Server(name=test-server, version=1.0.0, sessions=1)"
    }

    @Test
    fun `session toString shows its id, server name, version and connection state`() = runTest {
        val session = newServer().createSession(NoOpTransport())

        session.toString() shouldBe
            "ServerSession(sessionId=${session.sessionId}, name=test-server, version=1.0.0, connected=true)"

        session.close()

        session.toString() shouldBe
            "ServerSession(sessionId=${session.sessionId}, name=test-server, version=1.0.0, connected=false)"
    }

    private class NoOpTransport : Transport {
        private var onCloseBlock: (() -> Unit)? = null

        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() {
            onCloseBlock?.invoke()
        }

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit

        override fun onClose(block: () -> Unit) {
            onCloseBlock = block
        }

        override fun onError(block: (Throwable) -> Unit) = Unit
    }
}

package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test

class ServerCloseTest {

    @Test
    fun `close should return while sessions connect`() = runTest {
        repeat(50) {
            val server = Server(Implementation("test", "1.0"), ServerOptions(ServerCapabilities()))
            launch { repeat(3) { server.createSession(NoOpTransport()) } }
            withContext(Dispatchers.Default) {
                server.createSession(NoOpTransport())
                server.close()
            }
        }
    }

    private class NoOpTransport : AbstractTransport() {
        override suspend fun start() = Unit
        override suspend fun close() = invokeOnCloseCallback()
        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit
    }
}

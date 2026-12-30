package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ServerSessionCloseTest {

    @Test
    fun `should drop a session closed while connecting and still run onClose`() = runTest {
        val server = Server(Implementation("test", "1.0"), ServerOptions(ServerCapabilities()))
        var closed = false

        server.createSession(ClosedOnStartTransport()).onClose { closed = true }

        closed shouldBe true
        server.sessions.shouldBeEmpty()
    }

    private class ClosedOnStartTransport : AbstractTransport() {
        override suspend fun start() = invokeOnCloseCallback()
        override suspend fun close() = invokeOnCloseCallback()
        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit
    }
}

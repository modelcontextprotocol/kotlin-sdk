package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.io.Buffer
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ServerSessionLifecycleTest {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `should skip registration when stdin reaches EOF during startup`(subscribe: Boolean) = runBlocking<Unit> {
        val server = Server(Implementation("test", "1"), ServerOptions(ServerCapabilities()))
        var connected = false
        server.onConnect { connected = true }
        val transport = StdioServerTransport(input = Buffer(), output = Buffer()) {
            // Read EOF inline so the close callback runs before start returns.
            ioDispatcher = Dispatchers.Unconfined
        }

        try {
            server.createSession(transport, subscribeToFeatureNotifications = subscribe)
            server.sessions.shouldBeEmpty()
            connected shouldBe false
        } finally {
            server.close()
        }
    }
}

package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ClientToStringTest {

    @Test
    fun `toString shows the client name and version before connecting`() {
        val client = Client(Implementation("test-client", "1.0.0"))

        client.toString() shouldBe "Client(name=test-client, version=1.0.0, connected=false)"
    }

    @Test
    fun `toString shows a connected client`() = runTest {
        val client = Client(Implementation("test-client", "1.0.0"))

        client.connect(MockTransport())

        client.toString() shouldBe "Client(name=test-client, version=1.0.0, connected=true)"
    }

    @Test
    fun `toString uses the subclass name`() {
        class CustomClient : Client(Implementation("test-client", "1.0.0"))

        CustomClient().toString() shouldBe "CustomClient(name=test-client, version=1.0.0, connected=false)"
    }
}

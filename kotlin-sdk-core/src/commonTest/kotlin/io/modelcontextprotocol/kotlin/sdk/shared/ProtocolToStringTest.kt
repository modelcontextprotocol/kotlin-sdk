package io.modelcontextprotocol.kotlin.sdk.shared

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ProtocolToStringTest {

    @Test
    fun `toString reports a protocol that has no transport as not connected`() {
        TestProtocol().toString() shouldBe "TestProtocol(connected=false)"
    }

    @Test
    fun `toString reports a protocol with a transport as connected`() = runTest {
        val protocol = TestProtocol()

        protocol.connect(RecordingTransport())

        protocol.toString() shouldBe "TestProtocol(connected=true)"
    }

    @Test
    fun `toString reports a closed protocol as not connected`() = runTest {
        val protocol = TestProtocol()
        protocol.connect(RecordingTransport())

        protocol.close()

        protocol.toString() shouldBe "TestProtocol(connected=false)"
    }
}

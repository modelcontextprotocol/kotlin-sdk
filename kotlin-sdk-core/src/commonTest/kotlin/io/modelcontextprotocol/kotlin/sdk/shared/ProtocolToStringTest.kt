package io.modelcontextprotocol.kotlin.sdk.shared

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ProtocolToStringTest {

    @Test
    fun `should report not connected when there is no transport`() {
        TestProtocol().toString() shouldBe "TestProtocol(connected=false)"
    }

    @Test
    fun `should report connected after connecting a transport`() = runTest {
        val protocol = TestProtocol()

        protocol.connect(RecordingTransport())

        protocol.toString() shouldBe "TestProtocol(connected=true)"
    }

    @Test
    fun `should report not connected after close`() = runTest {
        val protocol = TestProtocol()
        protocol.connect(RecordingTransport())

        protocol.close()

        protocol.toString() shouldBe "TestProtocol(connected=false)"
    }
}

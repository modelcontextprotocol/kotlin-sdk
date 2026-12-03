package io.modelcontextprotocol.kotlin.sdk.internal

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlin.test.Test

@OptIn(InternalMcpApi::class)
class ImplementationTest {

    @Test
    fun `nameAndVersion should format as name at version`() {
        Implementation(name = "my-server", version = "2.1", title = "My Server").nameAndVersion() shouldBe
            "my-server@2.1"
    }
}

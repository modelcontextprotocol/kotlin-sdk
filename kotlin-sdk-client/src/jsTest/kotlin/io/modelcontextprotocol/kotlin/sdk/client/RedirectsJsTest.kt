package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import org.w3c.fetch.Response
import kotlin.js.Promise
import kotlin.test.Test

class RedirectsJsTest {

    @Test
    fun `fetch leaves redirects to the client`() = runTest {
        val modes = mutableListOf<String?>()
        val client = HttpClient(Js) {
            engine {
                fetch = { _, init ->
                    modes += init?.redirect as? String
                    Promise.resolve(Response())
                }
            }
        }

        client.get("http://example.com/mcp") { followRedirectsWithinOrigin(client) }

        modes shouldBe listOf("manual")
    }
}

package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.assertions.throwables.shouldThrow
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondRedirect
import io.ktor.client.request.get
import io.ktor.client.request.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CyclicBarrier
import kotlin.test.Test

class RedirectsConcurrencyTest {

    @Test
    fun `redirects are checked when the app sends its first request at the same time`() =
        runBlocking(Dispatchers.Default) {
            repeat(2_000) {
                val client = HttpClient(MockEngine { respondRedirect("http://other.example.com") })
                val start = CyclicBarrier(2)
                coroutineScope {
                    launch {
                        start.await()
                        client.post("http://example.com")
                    }
                    launch {
                        start.await()
                        shouldThrow<RedirectNotFollowedException> {
                            client.get("http://example.com") { followRedirectsWithinOrigin(client) }
                        }
                    }
                }
            }
        }
}

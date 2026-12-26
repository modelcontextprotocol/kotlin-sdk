package io.modelcontextprotocol.sample.parallel

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParallelClientsTest {

    private val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        configureServer()
    }

    private val httpClient = HttpClient(CIO) {
        install(SSE)
    }

    private lateinit var url: String

    @BeforeAll
    suspend fun beforeAll() {
        server.start(wait = false)
        url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/mcp"
    }

    @AfterAll
    fun afterAll() {
        httpClient.close()
        server.stop(500, 1000)
    }

    @Test
    suspend fun `should deliver to each client only its own notifications and result`() {
        val names = listOf("client-1", "client-2", "client-3")

        val reports = runClientsConcurrently(httpClient, names.associateWith { url })

        assertEquals(names, reports.map { it.name })
        reports.forEach { report ->
            assertEquals(
                (1..NOTIFICATION_COUNT).map { "[${report.name}] notification $it of $NOTIFICATION_COUNT" },
                report.notifications,
            )
            assertEquals("[${report.name}] done, sent $NOTIFICATION_COUNT notifications", report.result)
        }
        assertEquals(names.size, reports.mapNotNull { it.sessionId }.distinct().size)
    }
}

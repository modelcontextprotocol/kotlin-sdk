package org.kotlinlang.mcp.health

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.Test
import kotlin.test.assertEquals

class HealthRoutesTest {

    private fun healthApp(block: suspend (client: io.ktor.client.HttpClient) -> Unit) =
        testApplication {
            routing {
                healthRoutes()
            }
            val client = createClient { }
            block(client)
        }

    @Test
    fun `health returns 200 OK`() = healthApp { client ->
        val response = client.get("/health")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("OK", response.bodyAsText())
    }

    @Test
    fun `ready returns 200 READY`() = healthApp { client ->
        val response = client.get("/ready")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("READY", response.bodyAsText())
    }
}

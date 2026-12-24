package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.readUTF8Line
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Ktor starts the SSE response before the `sse {}` handler runs, so a client can see the response (and send a
 * request that makes the server reply on the standalone stream) before [StreamableHttpServerTransport.handleGetRequest]
 * attached anything. These tests hold the handler back to make that window deterministic: the route reserves the
 * stream, as [mcpStreamableHttp] does, and the handler only attaches once the test lets it.
 */
class StreamableHttpStandaloneReservationTest {

    private val transport = StreamableHttpServerTransport(
        StreamableHttpServerTransport.Configuration(enableJsonResponse = true),
    ).apply {
        onMessage { message ->
            if (message is JSONRPCRequest) send(JSONRPCResponse(message.id, EmptyResult()))
        }
    }

    /** One per expected GET, in arrival order: the handler reports it [reached] and waits on [gate] before attaching. */
    private class Ticket {
        val reached = CompletableDeferred<Unit>()

        /** `true` lets the handler attach its SSE session, `false` makes it return without attaching. */
        val gate = CompletableDeferred<Boolean>()
    }

    private val tickets = ArrayDeque<Ticket>()

    private fun newTicket(): Ticket = Ticket().also { tickets += it }

    private fun ApplicationTestBuilder.serve() {
        application {
            installMcpContentNegotiation()
            if (pluginOrNull(SSE) == null) install(SSE)
            routing {
                route("/mcp") {
                    install(
                        createRouteScopedPlugin("test-reserve") {
                            onCall { call ->
                                if (call.request.httpMethod == HttpMethod.Get) transport.reserveStandaloneStream(call)
                            }
                        },
                    )
                    post { transport.handleRequest(null, call) }
                    sse {
                        val ticket = tickets.removeFirst()
                        ticket.reached.complete(Unit)
                        try {
                            if (ticket.gate.await()) transport.handleRequest(this, call)
                        } finally {
                            call.releaseReservedStandaloneStream()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `messages sent before the handler attaches arrive in order after it does`() = testApplication {
        serve()
        val sessionId = client.initialize()
        val ticket = newTicket()

        client.openStream(sessionId).execute { stream ->
            withTimeout(5.seconds) { ticket.reached.await() }
            repeat(3) { transport.send(JSONRPCNotification(method = "notifications/held$it")) }
            ticket.gate.complete(true)
            stream.bodyAsChannel().readMethods(3) shouldContainInOrder
                listOf("notifications/held0", "notifications/held1", "notifications/held2")
        }
    }

    @Test
    fun `sends racing with the attach stay ordered`() = testApplication {
        serve()
        val sessionId = client.initialize()
        val ticket = newTicket()
        val total = 200

        client.openStream(sessionId).execute { stream ->
            withTimeout(5.seconds) { ticket.reached.await() }
            coroutineScope {
                val sender = launch {
                    repeat(total) { transport.send(JSONRPCNotification(method = "notifications/n$it")) }
                }
                ticket.gate.complete(true)
                sender.join()
            }
            val methods = stream.bodyAsChannel().readMethods(total)
            methods shouldBe List(total) { "notifications/n$it" }
        }
    }

    @Test
    fun `without any GET a server-initiated message is still dropped`() = testApplication {
        serve()
        val sessionId = client.initialize()
        transport.send(JSONRPCNotification(method = "notifications/early"))
        val ticket = newTicket()

        client.openStream(sessionId).execute { stream ->
            ticket.gate.complete(true)
            transport.send(JSONRPCNotification(method = "notifications/late"))
            stream.bodyAsChannel().readMethods(1) shouldBe listOf("notifications/late")
        }
    }

    @Test
    fun `a newer GET takes over messages sent after it was reserved`() = testApplication {
        serve()
        val sessionId = client.initialize()
        val first = newTicket()
        val second = newTicket()

        client.openStream(sessionId).execute { firstStream ->
            withTimeout(5.seconds) { first.reached.await() }
            client.openStream(sessionId).execute { secondStream ->
                withTimeout(5.seconds) { second.reached.await() }
                transport.send(JSONRPCNotification(method = "notifications/for-second"))
                first.gate.complete(true)
                second.gate.complete(true)
                secondStream.bodyAsChannel().readMethods(1) shouldBe listOf("notifications/for-second")
                // The replaced stream ends without ever carrying the message.
                firstStream.bodyAsChannel().readMethods(1) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `a GET that never attaches gives its slot back`() = testApplication {
        serve()
        val sessionId = client.initialize()
        val abandoned = newTicket()

        client.openStream(sessionId).execute {
            withTimeout(5.seconds) { abandoned.reached.await() }
            transport.send(JSONRPCNotification(method = "notifications/lost"))
            abandoned.gate.complete(false)
        }

        val ticket = newTicket()
        client.openStream(sessionId).execute { stream ->
            ticket.gate.complete(true)
            transport.send(JSONRPCNotification(method = "notifications/after"))
            stream.bodyAsChannel().readMethods(1) shouldBe listOf("notifications/after")
        }
    }

    @Test
    fun `closing the transport while a GET is reserved releases the handler`() = testApplication {
        serve()
        val sessionId = client.initialize()
        val ticket = newTicket()

        client.openStream(sessionId).execute { stream ->
            withTimeout(5.seconds) { ticket.reached.await() }
            transport.send(JSONRPCNotification(method = "notifications/held"))
            transport.close()
            ticket.gate.complete(true)
            withTimeout(5.seconds) { stream.bodyAsChannel().readLine() }.shouldBeNull()
        }
    }

    private suspend fun ByteReadChannel.readMethods(count: Int): List<String> = withTimeout(10.seconds) {
        buildList {
            while (size < count) {
                val line = readUTF8Line() ?: break
                if (line.startsWith("data:") && line.removePrefix("data:").isNotBlank()) {
                    add(
                        McpJson.decodeFromString(
                            JSONRPCMessage.serializer(),
                            line.removePrefix("data:").trim(),
                        ).method(),
                    )
                }
            }
        }
    }

    private fun JSONRPCMessage.method(): String = (this as JSONRPCNotification).method

    private suspend fun HttpClient.initialize(): String {
        val response = post("/mcp") {
            streamableHeaders()
            setBody(McpJson.encodeToString(JSONRPCMessage.serializer(), initializeRequest()))
        }
        return response.headers[MCP_SESSION_ID_HEADER].shouldNotBeNull()
    }

    private suspend fun HttpClient.openStream(sessionId: String): HttpStatement = prepareGet("/mcp") {
        header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
        header(MCP_SESSION_ID_HEADER, sessionId)
    }
}

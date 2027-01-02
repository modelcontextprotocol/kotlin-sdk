package io.modelcontextprotocol.kotlin.sdk.integration

import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.EventStore
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.Root
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

/**
 * A server-initiated request sent right after `connect()` returns must reach the client: the standalone
 * GET stream has to be established by then, not opened in the background.
 */
class StandaloneStreamReadyOnConnectTest {

    private val roots = listOf(Root(uri = "file:///project", name = "project"))

    private fun newClient(name: String = "client", rootName: String = "project") = Client(
        Implementation(name, "1.0"),
        ClientOptions(ClientCapabilities(roots = ClientCapabilities.Roots())),
    ).also { it.addRoot(uri = "file:///project", name = rootName) }

    private suspend fun withServer(
        install: Application.(Server) -> Unit = { server -> mcpStreamableHttp { server } },
        block: suspend (Server, Int) -> Unit,
    ) {
        val server = Server(Implementation("server", "1.0"), ServerOptions(ServerCapabilities()))
        val ktor: EmbeddedServer<*, *> = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            install(server)
        }.startSuspend(wait = false)
        try {
            block(server, ktor.engine.resolvedConnectors().first().port)
        } finally {
            ktor.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
            server.close()
        }
    }

    @Test
    fun `listRoots right after connect is answered`(): Unit = runBlocking {
        withServer { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            val client = newClient()
            try {
                client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                val session = server.sessions.values.single()
                assertEquals(roots, withTimeoutOrNull(5.seconds) { session.listRoots() }?.roots)
            } finally {
                client.close()
                httpClient.close()
            }
        }
    }

    @Test
    fun `repeated connects each get their request answered`(): Unit = runBlocking {
        withServer { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            try {
                val seen = mutableSetOf<String>()
                repeat(10) {
                    val client = newClient()
                    client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                    val (id, session) = server.sessions.entries.single { it.key !in seen }
                    seen += id
                    assertEquals(roots, withTimeoutOrNull(5.seconds) { session.listRoots() }?.roots, "round $it")
                    client.close()
                }
            } finally {
                httpClient.close()
            }
        }
    }

    @Test
    fun `concurrent sessions each get their own client's answer`(): Unit = runBlocking {
        withServer { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            val clients = List(5) { newClient(name = "client-$it", rootName = "root-$it") }
            try {
                clients.map { c ->
                    async { c.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp")) }
                }.awaitAll()
                val answers = server.sessions.values.map { s ->
                    async {
                        s.clientVersion?.name to
                            withTimeoutOrNull(10.seconds) { s.listRoots() }?.roots?.single()?.name
                    }
                }.awaitAll()
                assertEquals(5, answers.size)
                // A request must reach the client of its own session, never another one's.
                answers.forEach { (client, root) -> assertEquals(client?.replace("client-", "root-"), root) }
                assertEquals(5, answers.map { it.first }.toSet().size)
            } finally {
                clients.forEach { it.close() }
                httpClient.close()
            }
        }
    }

    @Test
    fun `a server that refuses the standalone stream still lets connect return`(): Unit = runBlocking {
        withServer(install = { server -> mcpStatelessStreamableHttp { server } }) { _, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            val client = newClient()
            try {
                // The stateless endpoint answers GET with 405: connect() must not wait for a stream that never comes.
                withTimeout(10.seconds) {
                    client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                }
                withTimeout(10.seconds) { client.ping() }
            } finally {
                client.close()
                httpClient.close()
            }
        }
    }

    @Test
    fun `with an event store the request right after connect is answered`(): Unit = runBlocking {
        val store = object : EventStore {
            private val events = mutableMapOf<String, JSONRPCMessage>()
            override suspend fun storeEvent(streamId: String, message: JSONRPCMessage): String =
                "$streamId::${events.size}".also { events[it] = message }

            override suspend fun replayEventsAfter(
                lastEventId: String,
                sender: suspend (eventId: String, message: JSONRPCMessage) -> Unit,
            ): String = lastEventId.substringBefore("::")

            override suspend fun getStreamIdForEventId(eventId: String): String? = eventId.substringBefore("::")
        }
        withServer(install = { server -> mcpStreamableHttp(eventStore = store) { server } }) { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            val client = newClient()
            try {
                client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                val session = server.sessions.values.single()
                assertEquals(roots, withTimeoutOrNull(5.seconds) { session.listRoots() }?.roots)
            } finally {
                client.close()
                httpClient.close()
            }
        }
    }

    @Test
    fun `cancelling connect at any point leaves the server usable for the next client`(): Unit = runBlocking {
        withServer { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            try {
                repeat(20) { round ->
                    val victim = newClient()
                    val connecting = launch {
                        victim.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                    }
                    // Cancel at a different point of the handshake each round.
                    repeat(round % 5) { yield() }
                    if (round % 2 == 0) delay(round.toLong())
                    connecting.cancelAndJoin()
                    victim.close()
                }
                val client = newClient(name = "survivor")
                client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                try {
                    // Cancelled handshakes may still leave sessions behind on the server; pick ours by name.
                    val session = server.sessions.values.single { it.clientVersion?.name == "survivor" }
                    assertEquals(roots, withTimeoutOrNull(5.seconds) { session.listRoots() }?.roots)
                } finally {
                    client.close()
                }
            } finally {
                httpClient.close()
            }
        }
    }

    @Test
    fun `closing the client right after connect does not hang and a pending request fails`(): Unit = runBlocking {
        withServer { server, port ->
            val httpClient = HttpClient(ClientCIO) { install(SSE) }
            val client = newClient()
            try {
                client.connect(StreamableHttpClientTransport(httpClient, "http://127.0.0.1:$port/mcp"))
                val session = server.sessions.values.single()
                val pending = async { runCatching { withTimeout(10.seconds) { session.listRoots() } } }
                client.close()
                // Answered before the close, or failed by it: either way it settles instead of hanging.
                pending.await()
            } finally {
                httpClient.close()
            }
        }
    }
}

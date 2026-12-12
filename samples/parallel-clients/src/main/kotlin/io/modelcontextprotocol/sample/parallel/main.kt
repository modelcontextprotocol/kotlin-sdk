package io.modelcontextprotocol.sample.parallel

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.sse.SSE
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.seconds

private const val CLIENT_COUNT = 3
private val NOTIFICATION_TIMEOUT = 5.seconds

/** What one client saw in its own session: the notifications its handler received and the tool result. */
data class ClientReport(
    val name: String,
    val sessionId: String?,
    val notifications: List<String>,
    val result: String,
)

/** Starts the demo server in-process, runs the clients against it concurrently and prints what each one received. */
fun main(): Unit = runBlocking {
    val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        configureServer()
    }.start(wait = false)

    try {
        val url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/mcp"

        // One Ktor HttpClient (one connection pool) serves all MCP clients; `use` closes it on every path.
        val reports = HttpClient(CIO) { install(SSE) }.use { httpClient ->
            println("Running $CLIENT_COUNT clients concurrently against one server")
            runClientsConcurrently(httpClient, (1..CLIENT_COUNT).associate { "client-$it" to url })
        }

        reports.forEach { report ->
            println("${report.name}, session ${report.sessionId}")
            report.notifications.forEach { println("  notification: $it") }
            println("  result: ${report.result}")
        }

        val sessions = reports.map { it.sessionId }.distinct().size
        val strays = reports.sumOf { report -> report.notifications.count { !it.startsWith("[${report.name}]") } }
        println("${reports.size} clients, $sessions sessions, $strays notifications delivered to the wrong client")
    } finally {
        server.stop(gracePeriodMillis = 500, timeoutMillis = 1000)
    }
}

/**
 * Runs one client per entry of [targets] (client name to server URL), all at the same time, and
 * returns their reports in the order of [targets].
 *
 * The clients run concurrently, each in its own coroutine. Whether they also run in parallel
 * depends on the caller's dispatcher: under `runBlocking` they share one thread and interleave at
 * suspension points, which is all that I/O-bound work needs.
 *
 * A failure is not caught here: the first client to fail cancels its siblings (structured
 * concurrency) and its exception is rethrown to the caller.
 */
suspend fun runClientsConcurrently(httpClient: HttpClient, targets: Map<String, String>): List<ClientReport> =
    coroutineScope {
        targets.map { (name, url) -> async { runClient(httpClient, name, url) } }.awaitAll()
    }

/** One client lifecycle: connect (initialize), call the tool, collect its notifications, end the session, close. */
suspend fun runClient(httpClient: HttpClient, name: String, url: String): ClientReport {
    // Each client has its own transport, hence its own MCP session on the server.
    val transport = httpClient.mcpStreamableHttpTransport(url)
    val client = Client(Implementation(name = name, version = "1.0.0"))

    // A handler belongs to one client, so it only ever sees notifications of that client's session.
    // It is called from the SDK's coroutines, hence the thread-safe holder.
    val notifications = MutableStateFlow(emptyList<String>())
    client.setNotificationHandler<LoggingMessageNotification>(Method.Defined.NotificationsMessage) { notification ->
        val data = notification.params.data
        notifications.update { it + ((data as? JsonPrimitive)?.content ?: data.toString()) }
        CompletableDeferred(Unit)
    }

    try {
        client.connect(transport)
        val sessionId = transport.sessionId

        val result = client.callTool(name = NOTIFICATION_TOOL, arguments = mapOf("caller" to name))
        val text = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        // A tool reports its own failures in the result, not as an exception.
        check(result.isError != true) { "$name: $NOTIFICATION_TOOL failed: $text" }

        // The result and the notifications travel on different HTTP streams, so the result can
        // overtake the last notifications: wait for the ones still on their way.
        withTimeoutOrNull(NOTIFICATION_TIMEOUT) { notifications.first { it.size >= NOTIFICATION_COUNT } }
            ?: error("$name: received ${notifications.value.size} of $NOTIFICATION_COUNT notifications")

        // Ask the server to drop the session now. close() alone only releases the client side
        // and leaves the session on the server until its idle timeout.
        transport.terminateSession()

        return ClientReport(name, sessionId, notifications.value, text)
    } finally {
        // Close the client even when this coroutine is being cancelled.
        withContext(NonCancellable) { client.close() }
    }
}

package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Regression for https://github.com/modelcontextprotocol/kotlin-sdk/issues/1225
 *
 * A list-changed notification sent in the window between [io.modelcontextprotocol.kotlin.sdk.shared.Protocol]
 * clearing `connectionRef` and `onClose()` unsubscribing the session must not escape as an uncaught
 * `IllegalStateException: Not connected`.
 */
class SessionCloseListChangedNotificationTest {

    @OptIn(InternalCoroutinesApi::class)
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `list changed notification during session close should not throw uncaught Not connected`(): Unit =
        runBlocking(Dispatchers.Default) {
            // Released once the session notification job has attempted the send inside the close window:
            // either the failure escaped as an uncaught exception, or it was logged by the job.
            val sendAttempted = CountDownLatch(1)
            val windowHit = AtomicBoolean(false)

            val uncaught = CopyOnWriteArrayList<Throwable>()
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, exception ->
                uncaught += exception
                if (isNotConnected(exception)) sendAttempted.countDown()
                previousHandler?.uncaughtException(thread, exception)
            }

            val previousErr = System.err
            val server = Server(
                Implementation("test server", "1.0"),
                ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true))),
            )
            val client = Client(Implementation("test client", "1.0"))

            try {
                // Register before connect so adding the tool does not emit a list-changed notification
                // to an already-subscribed session.
                val handlerReady = CompletableDeferred<Unit>()
                server.addTool("hang-until-cancel", "Hangs until the session is cancelled") {
                    val job = currentCoroutineContext()[Job] ?: error("Tool handler has no Job")
                    job.invokeOnCompletion(onCancelling = true) {
                        // Runs synchronously inside Protocol.doClose, after connectionRef = null and
                        // before onClose()/unsubscribeSession. Emit tools/list_changed here and hold
                        // doClose until the session notification job has attempted to send it.
                        server.addTool("added-during-close", "Registered in the doClose window") {
                            CallToolResult(emptyList())
                        }
                        windowHit.set(sendAttempted.await(SEND_ATTEMPT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                    handlerReady.complete(Unit)
                    awaitCancellation()
                }

                val session = connect(server, client)

                // The SDK logs through slf4j-simple, which has no pluggable appender; tap stderr only for
                // the failed-send warning that names this test's session id.
                val failedSendLog = "Failed to send notification notifications/tools/list_changed " +
                    "for sessionId: ${session.sessionId}"
                val stderrTap = LineTapPrintStream(previousErr) { line ->
                    if (failedSendLog in line) sendAttempted.countDown()
                }
                System.setErr(stderrTap)

                val toolCall = launch {
                    runCatching { client.callTool("hang-until-cancel", emptyMap()) }
                }
                withTimeout(5.seconds) { handlerReady.await() }

                // Client disconnect closes the session transport and enters Protocol.doClose.
                client.close()
                toolCall.join()
                server.close()

                withClue("Session notification job never attempted a send inside the doClose window") {
                    windowHit.get().shouldBeTrue()
                }
                val notConnected = uncaught.filter(::isNotConnected)
                withClue(notConnected.joinToString("\n") { it.stackTraceToString() }) {
                    notConnected.shouldBeEmpty()
                }
            } finally {
                System.setErr(previousErr)
                runCatching { client.close() }
                runCatching { server.close() }
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }

    private fun isNotConnected(throwable: Throwable): Boolean =
        generateSequence(throwable) { it.cause }.any { it is IllegalStateException && it.message == "Not connected" }

    /** Forwards everything to [delegate] and reports each completed line to [onLine]. */
    private class LineTapPrintStream(delegate: PrintStream, onLine: (String) -> Unit) :
        PrintStream(LineTapOutputStream(delegate, onLine), true)

    private class LineTapOutputStream(private val delegate: PrintStream, private val onLine: (String) -> Unit) :
        OutputStream() {
        private val buffer = StringBuilder()

        @Synchronized
        override fun write(b: Int) {
            delegate.write(b)
            if (b == '\n'.code) {
                onLine(buffer.toString())
                buffer.setLength(0)
            } else {
                buffer.append(b.toChar())
            }
        }

        override fun flush() {
            delegate.flush()
        }
    }

    private companion object {
        const val SEND_ATTEMPT_TIMEOUT_SECONDS = 5L
    }
}

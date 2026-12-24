package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * kotlin-logging is initialized once per process, by the first logger created, so this test runs a stdio server
 * in a JVM of its own, where the SDK creates the first logger as it does in an ordinary stdio server.
 */
class StdioServerStdoutTest {

    @Test
    fun `stdout of a stdio server carries only MCP messages`() {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("java.class.path")
        val stderr = File.createTempFile("stdio-server", ".log")
        val builder = ProcessBuilder(java, "-cp", classpath, StdioServerMain::class.java.name)
            .redirectError(stderr)
        // kotlin-logging's own default: print the startup message
        builder.environment().remove("KOTLIN_LOGGING_STARTUP_MESSAGE")
        val process = builder.start()
        try {
            process.outputStream.bufferedWriter().run {
                write(INITIALIZE_REQUEST)
                newLine()
                flush()
            }
            val stdout = process.inputStream.bufferedReader()
            val firstLine = CompletableFuture.supplyAsync { stdout.readLine() }.get(30, TimeUnit.SECONDS)

            withClue("first stdout line: $firstLine; stderr: ${stderr.readText().takeLast(2000)}") {
                firstLine.shouldNotBeNull()
                McpJson.parseToJsonElement(firstLine).jsonObject["id"]?.jsonPrimitive?.int shouldBe 1
            }
        } finally {
            process.destroy()
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
            stderr.delete()
        }
    }

    private companion object {
        const val INITIALIZE_REQUEST =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",""" +
                """"capabilities":{},"clientInfo":{"name":"stdout-test","version":"1.0"}}}"""
    }
}

/** A stdio server set up like samples/weather-stdio-server, run by [StdioServerStdoutTest] in a JVM of its own. */
object StdioServerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val server = Server(
            serverInfo = Implementation(name = "stdout-test", version = "1.0"),
            options = ServerOptions(capabilities = ServerCapabilities()),
        )
        val transport = StdioServerTransport(
            input = System.`in`.asSource().buffered(),
            output = System.out.asSink().buffered(),
        )
        runBlocking {
            val session = server.createSession(transport)
            val done = Job()
            session.onClose { done.complete() }
            done.join()
        }
    }
}

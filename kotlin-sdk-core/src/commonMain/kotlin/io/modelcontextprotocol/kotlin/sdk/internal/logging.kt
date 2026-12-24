package io.modelcontextprotocol.kotlin.sdk.internal

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration

/**
 * Creates a logger for an SDK class or file, named after the place that calls it, like [KotlinLogging.logger].
 *
 * kotlin-logging prints `kotlin-logging: initializing... active logger factory: ...` to stdout when the first logger
 * of the process is created. A stdio server's stdout must carry nothing but MCP messages, and the first logger
 * there is usually one of the SDK's, so [KotlinLoggingConfiguration.logStartupMessage] is set to `false` before
 * the SDK creates a logger. This takes precedence over `-Dkotlin-logging.logStartupMessage` and
 * `KOTLIN_LOGGING_STARTUP_MESSAGE` when an SDK logger is the first one. Once kotlin-logging is initialized the
 * setting no longer matters: an application that creates a logger of its own before the SDK gets the message as it
 * did before.
 */
public fun mcpLogger(func: () -> Unit): KLogger {
    KotlinLoggingConfiguration.logStartupMessage = false
    return KotlinLogging.logger(func)
}

/** Creates a logger with the given [name], with the kotlin-logging startup message switched off like [mcpLogger]. */
public fun mcpLogger(name: String): KLogger {
    KotlinLoggingConfiguration.logStartupMessage = false
    return KotlinLogging.logger(name)
}

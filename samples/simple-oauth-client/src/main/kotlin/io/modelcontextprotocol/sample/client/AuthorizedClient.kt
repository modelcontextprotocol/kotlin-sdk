package io.modelcontextprotocol.sample.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.sse.SSE
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import kotlinx.coroutines.CancellationException

/**
 * Connects to a protected MCP server at [serverUrl], signing in with [oauthFlow] when the server
 * answers `401 Unauthorized`.
 *
 * Signing in waits for the user to finish in the browser, so it never runs inside an MCP request:
 * every request, `initialize` included, is bound by the SDK's request timeout. Instead, [connect]
 * lets the first attempt fail with `401`, signs in, and connects again with the access token.
 */
class AuthorizedClient(private val serverUrl: String, private val oauthFlow: OAuthFlow) : AutoCloseable {

    @Volatile
    private var accessToken: String? = null

    /** The `WWW-Authenticate` header of the latest `401` response. */
    @Volatile
    private var challenge: String? = null

    /** The HTTP client for the MCP server. Every request carries the current access token. */
    val httpClient: HttpClient = HttpClient(CIO) {
        install(SSE)
        // The SDK times out each MCP request itself; CIO's default 15-second limit would also cut off
        // tool calls that run or stream their results for longer.
        install(HttpTimeout) {
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
    }.apply {
        plugin(HttpSend).intercept { request ->
            accessToken?.let { request.headers[HttpHeaders.Authorization] = "Bearer $it" }
            execute(request).also { call ->
                if (call.response.status == HttpStatusCode.Unauthorized) {
                    challenge = call.response.headers[HttpHeaders.WWWAuthenticate]
                }
            }
        }
    }

    /** Connects an MCP client over Streamable HTTP, signing in first if the server asks for it. */
    suspend fun connect(): Client {
        try {
            return httpClient.mcpStreamableHttp(serverUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!e.isUnauthorized()) throw e
        }
        accessToken = oauthFlow.authorize(serverUrl, challenge)
        return httpClient.mcpStreamableHttp(serverUrl)
    }

    // The SDK may wrap the transport's error, for example in an McpException.
    private fun Throwable.isUnauthorized(): Boolean = generateSequence(this) { it.cause }
        .filterIsInstance<StreamableHttpError>()
        .any { it.code == HttpStatusCode.Unauthorized.value }

    override fun close() {
        httpClient.close()
    }
}

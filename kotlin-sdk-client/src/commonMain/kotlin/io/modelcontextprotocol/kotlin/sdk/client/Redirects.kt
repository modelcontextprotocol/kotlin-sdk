package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpSendPipeline
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.http.isSecure
import io.ktor.util.AttributeKey

private const val OPAQUE_REDIRECT_STATUS = 0

private class FirstHop(var url: Url? = null)

private val McpFirstHop = AttributeKey<FirstHop>("McpFirstHop")
private val McpRedirectCheckInstalled = AttributeKey<Unit>("McpRedirectCheckInstalled")

internal class RedirectNotFollowedException(message: String) : IllegalStateException(message) {
    constructor(target: Url) : this(
        "Redirect to ${target.safeOrigin}${target.encodedPath} not followed; " +
            "use that URL as the endpoint if it is the intended server",
    )
}

internal fun HttpRequestBuilder.followRedirectsWithinOrigin(client: HttpClient) {
    client.attributes.computeIfAbsent(McpRedirectCheckInstalled) {
        client.sendPipeline.intercept(HttpSendPipeline.Before) {
            val firstHop = context.attributes.getOrNull(McpFirstHop) ?: return@intercept
            val url = context.url.build()
            val first = firstHop.url ?: url
            firstHop.url = first
            if (!first.isWithinOrigin(url)) throw RedirectNotFollowedException(url)
            val call = proceed() as HttpClientCall
            if (call.response.status.value == OPAQUE_REDIRECT_STATUS) {
                throw RedirectNotFollowedException(
                    "Redirect not followed: this runtime does not expose where it points",
                )
            }
        }
    }
    attributes.put(McpFirstHop, FirstHop())
    disableEngineRedirects()
}

internal expect fun HttpRequestBuilder.disableEngineRedirects()

/** Scheme, host and non-default port, without user info, so it is safe to put into error messages. */
internal val Url.safeOrigin: String
    get() = "${protocol.name}://$hostWithPortIfSpecified"

private fun Url.isWithinOrigin(other: Url): Boolean {
    if (!host.equals(other.host, ignoreCase = true)) return false
    if (protocol.isSecure() == other.protocol.isSecure()) return port == other.port
    return other.protocol.isSecure() && port == protocol.defaultPort && other.port == other.protocol.defaultPort
}

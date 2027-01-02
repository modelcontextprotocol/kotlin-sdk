package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.request
import io.ktor.client.utils.HttpRequestIsReadyForSending
import io.ktor.client.utils.HttpResponseReceived
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.http.isSecure
import io.ktor.util.AttributeKey

private const val OPAQUE_REDIRECT_STATUS = 0

private class RedirectChain(var start: Url? = null)

private val McpRedirectChain = AttributeKey<RedirectChain>("McpRedirectChain")
private val McpRedirectCheckInstalled = AttributeKey<Unit>("McpRedirectCheckInstalled")

internal class RedirectNotFollowedException(message: String) : IllegalStateException(message) {
    constructor(target: Url) : this(
        "Redirect to ${target.safeOrigin}${target.encodedPath} not followed; " +
            "use that URL as the endpoint if it is the intended server",
    )
}

internal fun HttpRequestBuilder.followRedirectsWithinOrigin(client: HttpClient) {
    client.attributes.computeIfAbsent(McpRedirectCheckInstalled) {
        client.monitor.subscribe(HttpResponseReceived) { response ->
            val chain = response.request.attributes.getOrNull(McpRedirectChain) ?: return@subscribe
            when (response.status.value) {
                OPAQUE_REDIRECT_STATUS -> throw RedirectNotFollowedException(
                    "Redirect not followed: this runtime does not expose where it points",
                )

                in 300..399 -> chain.start = chain.start ?: response.request.url

                else -> chain.start = null
            }
        }
        client.monitor.subscribe(HttpRequestIsReadyForSending) { request ->
            val start = request.attributes.getOrNull(McpRedirectChain)?.start ?: return@subscribe
            val target = request.url.build()
            if (!target.isWithinOriginOf(start)) throw RedirectNotFollowedException(target)
        }
    }
    attributes.put(McpRedirectChain, RedirectChain())
    disableEngineRedirects()
}

internal expect fun HttpRequestBuilder.disableEngineRedirects()

internal val Url.safeOrigin: String
    get() = "${protocol.name}://$hostWithPortIfSpecified"

private fun Url.isWithinOriginOf(source: Url): Boolean = when {
    !host.equals(source.host, ignoreCase = true) -> false
    protocol.isSecure() == source.protocol.isSecure() -> port == source.port
    else -> protocol.isSecure() && port == protocol.defaultPort && source.port == source.protocol.defaultPort
}

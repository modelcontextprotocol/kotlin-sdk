package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.utils.io.readRemaining
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_PATH
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Opt-in discovery of remote MCP servers. This client makes no MCP connection and never follows
 * redirects. Supply a credential-free Ktor [engine] that does not follow redirects itself and
 * configure its network policy before fetching URLs from untrusted publishers. The caller owns
 * the engine and any cache. HTTP is accepted only for local development on loopback.
 */
@ExperimentalMcpApi
public class ServerCardClient(engine: HttpClientEngine) : AutoCloseable {
    private val http = HttpClient(engine) { followRedirects = false }

    /**
     * Fetches the well-known AI Catalog on the origin of [url], ignoring its path and query.
     * Accepts a bare domain (HTTPS by default) or an absolute URL.
     */
    public suspend fun fetchAiCatalog(url: String): AiCatalog {
        val origin = discoveryUrl(if ("://" in url) url else "https://$url")
        val catalogUrl = URLBuilder(origin).apply {
            encodedPath = AI_CATALOG_PATH
            parameters.clear()
            trailingQuery = false
            fragment = ""
        }.build()
        return discoveryJson.decodeFromString(checkNotNull(fetch(catalogUrl, AI_CATALOG_MEDIA_TYPE).body))
    }

    /**
     * Reads a Server Card entry, making a request only for a hosted card. An inline card cannot
     * provide trusted extension information. The entry and all advisory metadata are unverified.
     */
    public suspend fun fetchServerCard(
        entry: AiCatalog.Entry,
        previous: DiscoveredServerCard? = null,
    ): DiscoveredServerCard {
        require(entry.type == SERVER_CARD_MEDIA_TYPE) { "AI Catalog entry is not an MCP Server Card" }
        return entry.url?.let { fetchServerCard(it, previous) }
            ?: DiscoveredServerCard(
                discoveryJson.decodeFromJsonElement(ServerCard.serializer(), checkNotNull(entry.data)),
                null,
                null,
                null,
            )
    }

    /**
     * Fetches a hosted card from its exact [url]. Pass a [previous] result for the same URL
     * to revalidate it once stale. A 304 reuses its card and updates its cache headers.
     */
    public suspend fun fetchServerCard(url: String, previous: DiscoveredServerCard? = null): DiscoveredServerCard {
        val source = discoveryUrl(url)
        val cached = previous?.takeIf { it.url == source }
        val result = fetch(source, SERVER_CARD_MEDIA_TYPE, cached?.etag)
        return if (result.body == null) {
            checkNotNull(cached).revalidated(result.etag, result.cacheControl)
        } else {
            DiscoveredServerCard(discoveryJson.decodeFromString(result.body), source, result.etag, result.cacheControl)
        }
    }

    override fun close() {
        http.close()
    }

    private suspend fun fetch(url: Url, mediaType: String, etag: String? = null): DiscoveryResponse =
        http.prepareGet(url) {
            accept(ContentType.parse(mediaType))
            if (etag != null) header(HttpHeaders.IfNoneMatch, etag)
        }.execute { response ->
            check(response.call.request.url == url) { "Discovery requests must not follow redirects" }
            val responseEtag = response.headers[HttpHeaders.ETag]
            val cacheControl = response.headers[HttpHeaders.CacheControl]
            if (response.status == HttpStatusCode.NotModified && etag != null) {
                DiscoveryResponse(null, responseEtag, cacheControl)
            } else {
                check(response.status == HttpStatusCode.OK) {
                    "Discovery request failed: HTTP ${response.status.value}"
                }
                val type = response.contentType()?.withoutParameters()?.toString()
                check(type == mediaType || type == "application/json") { "Expected $mediaType, received $type" }
                val bytes = response.bodyAsChannel().readRemaining(MAX_DOCUMENT_BYTES + 1).readByteArray()
                check(bytes.size <= MAX_DOCUMENT_BYTES) { "Discovery document exceeds $MAX_DOCUMENT_BYTES bytes" }
                DiscoveryResponse(bytes.decodeToString(throwOnInvalidSequence = true), responseEtag, cacheControl)
            }
        }

    private data class DiscoveryResponse(val body: String?, val etag: String?, val cacheControl: String?)
}

/**
 * Advisory discovery metadata and HTTP cache headers. [card] omits remote `extensionsInfo`;
 * obtain that information only via [trustedExtensionsInfo] for the actual connection endpoint.
 */
@ExperimentalMcpApi
public class DiscoveredServerCard internal constructor(
    private val document: ServerCard,
    public val url: Url?,
    public val etag: String?,
    public val cacheControl: String?,
) {
    public val card: ServerCard = document.copy(remotes = document.remotes?.map { it.copy(extensionsInfo = null) })

    /**
     * Returns extension metadata only for an HTTPS card hosted on the connection's origin.
     * Supply [resolvedRemoteUrl] after substituting variables when the remote has a template.
     * The presence of metadata is not evidence that the server supports an extension.
     */
    public fun trustedExtensionsInfo(remoteIndex: Int, resolvedRemoteUrl: String? = null): Map<String, JsonObject>? {
        val source = url?.takeIf { it.protocol == URLProtocol.HTTPS } ?: return null
        val remote = document.remotes.orEmpty()[remoteIndex]
        val endpoint = if ('{' in remote.url) resolvedRemoteUrl ?: return null else remote.url
        val target = parseHttpUrl(endpoint)
        if (resolvedRemoteUrl != null && !target.sameOrigin(parseHttpUrl(resolvedRemoteUrl))) return null
        return remote.extensionsInfo.takeIf { source.sameOrigin(target) }
    }

    internal fun revalidated(etag: String?, cacheControl: String?): DiscoveredServerCard =
        DiscoveredServerCard(document, url, etag ?: this.etag, cacheControl ?: this.cacheControl)
}

private const val MAX_DOCUMENT_BYTES = 1024L * 1024L
private val discoveryJson = Json(McpJson) { isLenient = false }
private val absoluteHttpUrl = Regex("""https?://[^/?#\\\s]+(?:[/?#][^\\\s]*)?""", RegexOption.IGNORE_CASE)

private fun Url.sameOrigin(other: Url): Boolean =
    protocol == other.protocol && host.equals(other.host, ignoreCase = true) && port == other.port

private fun parseHttpUrl(raw: String): Url {
    require(absoluteHttpUrl.matches(raw)) { "Discovery requires an absolute HTTP(S) URL" }
    val url = Url(raw)
    require(url.host.isNotEmpty() && url.user == null && url.password == null && url.fragment.isEmpty()) {
        "Discovery URLs must have a host and cannot contain credentials or a fragment"
    }
    return url
}

private fun discoveryUrl(raw: String): Url = parseHttpUrl(raw).also {
    require(it.protocol == URLProtocol.HTTPS || it.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")) {
        "Discovery requires HTTPS except on loopback for local development"
    }
}

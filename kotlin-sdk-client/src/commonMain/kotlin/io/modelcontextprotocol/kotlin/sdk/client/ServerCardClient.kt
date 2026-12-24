@file:OptIn(ExperimentalMcpApi::class)

package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.URLParserException
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_PATH
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Fetches Server Cards and AI Catalogs without making an MCP connection.
 *
 * @param httpClient Optional caller-owned, credential-free client. The default uses the platform's installed
 * Ktor engine and disables redirects. This class rejects redirect responses and does not follow them itself.
 * @param injectedClientDoesNotFollowRedirects Set only when the injected client and its engine never follow
 * redirects. By default, cards from an injected client cannot supply trusted extension metadata.
 */
@ExperimentalMcpApi
public class ServerCardClient(
    httpClient: HttpClient? = null,
    private val injectedClientDoesNotFollowRedirects: Boolean = false,
) : AutoCloseable {
    private val ownsClient = httpClient == null
    private val http = httpClient ?: HttpClient { followRedirects = false }

    /**
     * Fetches a Server Card from an exact URL.
     *
     * @param url Absolute URL, such as `https://example.com/mcp/server-card`.
     * @param etag Optional validator for this URL from the caller's cache.
     * @return The validated card and cache headers, or a not-modified result.
     */
    public suspend fun fetchServerCard(url: String, etag: String? = null): ServerCardFetchResult<DiscoveredServerCard> {
        val source = discoveryUrl(url)
        return fetch(source, cardMediaType, etag) { body ->
            val trustedSource = source.takeIf {
                it.protocol == URLProtocol.HTTPS && (ownsClient || injectedClientDoesNotFollowRedirects)
            }
            DiscoveredServerCard(discoveryJson.decodeFromString(body), trustedSource)
        }
    }

    /**
     * Fetches an AI Catalog. A bare domain uses HTTPS; a domain or origin uses the well-known path.
     *
     * @param domainOrUrl Domain, origin, or an exact catalog URL with a non-root path or query.
     * @param etag Optional validator for this URL from the caller's cache.
     * @return The validated catalog and cache headers, or a not-modified result.
     */
    public suspend fun fetchAiCatalog(domainOrUrl: String, etag: String? = null): ServerCardFetchResult<AiCatalog> {
        val url = discoveryUrl(if ("://" in domainOrUrl) domainOrUrl else "https://$domainOrUrl")
        val source = if (url.encodedPath in listOf("", "/") && url.parameters.isEmpty() && !url.trailingQuery) {
            URLBuilder(url).apply { encodedPath = AI_CATALOG_PATH }.build()
        } else {
            url
        }
        return fetch(source, catalogMediaType, etag) { discoveryJson.decodeFromString(it) }
    }

    /**
     * Discovers Server Card entries in catalog order. Inline cards are advisory.
     *
     * @param catalog Catalog to discover cards from.
     * @return One result per matching entry, including failures for invalid or unavailable cards.
     */
    public suspend fun discoverServerCards(catalog: AiCatalog): List<ServerCardDiscoveryEntry> {
        val cards = mutableListOf<ServerCardDiscoveryEntry>()
        for (entry in catalog.entries) {
            if (!entry.isServerCard()) continue
            val result = try {
                val url = entry.url
                val card = if (url == null) {
                    val data = checkNotNull(entry.data)
                    val document = discoveryJson.decodeFromJsonElement(ServerCard.serializer(), data)
                    DiscoveredServerCard(document, null)
                } else {
                    when (val response = fetchServerCard(url)) {
                        is ServerCardFetchResult.Fetched -> response.document
                        is ServerCardFetchResult.NotModified -> error("Unconditional request returned not modified")
                    }
                }
                Result.success(card)
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: IllegalArgumentException) {
                Result.failure(e)
            }
            cards += ServerCardDiscoveryEntry(entry.identifier, result)
        }
        return cards
    }

    /** Closes the default HTTP client, if used. Does not close an injected client. */
    override fun close() {
        if (ownsClient) http.close()
    }

    private suspend fun <T> fetch(
        url: Url,
        mediaType: ContentType,
        etag: String?,
        decode: (String) -> T,
    ): ServerCardFetchResult<T> = http.prepareGet(url) {
        expectSuccess = false
        accept(mediaType)
        if (etag != null) header(HttpHeaders.IfNoneMatch, etag)
    }.execute { response ->
        if (response.call.request.url != url) throw IOException("Discovery request followed a redirect")
        val responseEtag = response.headers[HttpHeaders.ETag]
        val cacheControl = response.headers[HttpHeaders.CacheControl]
        if (response.status == HttpStatusCode.NotModified && etag != null) {
            ServerCardFetchResult.NotModified(responseEtag ?: etag, cacheControl)
        } else {
            if (response.status.value !in 200..299) {
                throw IOException("Discovery request failed: HTTP ${response.status.value}")
            }
            val type = try {
                response.contentType()?.withoutParameters()
            } catch (e: BadContentTypeFormatException) {
                throw IOException("Invalid discovery response Content-Type", e)
            }
            if (type?.matchesType(mediaType) != true && type?.matchesType(ContentType.Application.Json) != true) {
                throw IOException("Expected $mediaType, received $type")
            }
            ServerCardFetchResult.Fetched(decode(response.bodyAsText()), responseEtag, cacheControl)
        }
    }
}

/** Result of fetching or conditionally revalidating a discovery document. */
@ExperimentalMcpApi
public sealed interface ServerCardFetchResult<out T> {
    /** Validator to store with the cached document, if available. */
    public val etag: String?

    /** Response cache policy, if provided by the server. */
    public val cacheControl: String?

    /**
     * Represents a fresh discovery document.
     *
     * @property document Validated discovery document.
     * @param etag Response validator, if present.
     * @param cacheControl Response cache policy, if present.
     */
    public data class Fetched<T>(
        public val document: T,
        override val etag: String?,
        override val cacheControl: String?,
    ) : ServerCardFetchResult<T>

    /**
     * Represents HTTP 304 from a conditional request. Reuse the cached document.
     *
     * @param etag Response validator or, if absent, the requested validator.
     * @param cacheControl New cache policy, or `null` to retain the cached policy.
     */
    public data class NotModified(override val etag: String, override val cacheControl: String?) :
        ServerCardFetchResult<Nothing>
}

/**
 * Represents the outcome of discovering one catalog entry.
 *
 * @property identifier Catalog entry identifier.
 * @property result Discovered card or an error specific to this entry.
 */
@ExperimentalMcpApi
public class ServerCardDiscoveryEntry internal constructor(
    public val identifier: String,
    public val result: Result<DiscoveredServerCard>,
)

/** A discovered Server Card whose [card] contains advisory metadata and omits `extensionsInfo`. */
@ExperimentalMcpApi
public class DiscoveredServerCard internal constructor(
    private val document: ServerCard,
    private val trustedSource: Url?,
) {
    /** Advisory card metadata. Verify claims against the live connection where applicable. */
    public val card: ServerCard = document.copy(remotes = document.remotes?.map { it.copy(extensionsInfo = null) })

    /**
     * Returns extension metadata only if the card and the remote share an HTTPS origin.
     *
     * @param remoteIndex Index of the selected remote in the card.
     * @param resolvedRemoteUrl Actual remote endpoint, required for templated remotes after substitution.
     * @return Trusted metadata, or `null` if absent or the provenance checks fail. Presence does not
     * indicate that the live connection supports an extension.
     */
    public fun trustedExtensionsInfo(remoteIndex: Int, resolvedRemoteUrl: String? = null): Map<String, JsonObject>? {
        val source = trustedSource ?: return null
        val remote = document.remotes?.getOrNull(remoteIndex) ?: return null
        val endpoint = resolvedRemoteUrl ?: remote.url
        if ('{' in endpoint || '}' in endpoint) return null
        return try {
            val target = parseHttpUrl(endpoint)
            if ('{' !in remote.url && !target.sameOrigin(parseHttpUrl(remote.url))) {
                return null
            }
            remote.extensionsInfo.takeIf { source.sameOrigin(target) }
        } catch (_: IllegalArgumentException) {
            null // An invalid endpoint cannot establish an origin.
        }
    }
}

private val cardMediaType = ContentType.parse(SERVER_CARD_MEDIA_TYPE)
private val catalogMediaType = ContentType.parse(AI_CATALOG_MEDIA_TYPE)
private val discoveryJson = Json(McpJson) { isLenient = false }
private val absoluteHttpUrl = Regex("""https?://[^/?#\\\s]+(?:[/?#][^\\\s]*)?""", RegexOption.IGNORE_CASE)
private val loopbackHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]")

private fun AiCatalog.Entry.isServerCard(): Boolean = try {
    val entryType = ContentType.parse(type)
    entryType.parameters.isEmpty() && entryType.matchesType(cardMediaType)
} catch (_: BadContentTypeFormatException) {
    false // Non-media-type identifiers can describe other catalog artifacts.
}

private fun ContentType.matchesType(other: ContentType): Boolean =
    contentType.equals(other.contentType, ignoreCase = true) &&
        contentSubtype.equals(other.contentSubtype, ignoreCase = true)

private fun Url.sameOrigin(other: Url): Boolean =
    protocol == other.protocol && host.equals(other.host, ignoreCase = true) && port == other.port

private fun parseHttpUrl(raw: String): Url {
    require(absoluteHttpUrl.matches(raw) && '#' !in raw) {
        "Discovery requires an absolute HTTP(S) URL without a fragment"
    }
    val url = try {
        Url(raw)
    } catch (e: URLParserException) {
        throw IllegalArgumentException("Invalid discovery URL", e)
    }
    require(url.host.isNotEmpty() && url.user == null && url.password == null) {
        "Discovery URLs must have a host and cannot contain credentials"
    }
    return url
}

private fun discoveryUrl(raw: String): Url = parseHttpUrl(raw).also {
    require(it.protocol == URLProtocol.HTTPS || it.host.lowercase() in loopbackHosts) {
        "Discovery requires HTTPS except on loopback for local development"
    }
}

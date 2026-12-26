package io.modelcontextprotocol.kotlin.sdk.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.util.sha256
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_PATH
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard

/**
 * Serves a static [card] at [path], relative to this route. Mount it at `server-card` beneath
 * the Streamable HTTP endpoint, or use another unreserved path and advertise it in the AI Catalog.
 */
@ExperimentalMcpApi
public fun Route.mcpServerCard(path: String, card: ServerCard) {
    require(!path.trimStart('/').startsWith(".well-known/")) { "Server Cards do not have a well-known path" }
    publicDiscoveryDocument(path, SERVER_CARD_MEDIA_TYPE, McpJson.encodeToString(card))
}

/** Serves the site-wide [catalog]. Register on the application's routing root. */
@ExperimentalMcpApi
public fun Route.mcpAiCatalog(catalog: AiCatalog) {
    catalog.entries.filter { it.type == SERVER_CARD_MEDIA_TYPE }.forEach { entry ->
        entry.data?.let { McpJson.decodeFromJsonElement(ServerCard.serializer(), it) }
    }
    publicDiscoveryDocument(AI_CATALOG_PATH, AI_CATALOG_MEDIA_TYPE, McpJson.encodeToString(catalog))
}

private fun Route.publicDiscoveryDocument(path: String, mediaType: String, document: String) {
    val bytes = document.encodeToByteArray()
    val etag = "\"${sha256(bytes).toHexString()}\""
    val contentType = ContentType.parse(mediaType)
    get(path) {
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.AccessControlExposeHeaders, HttpHeaders.ETag)
        call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
        call.response.header(HttpHeaders.ETag, etag)
        val validators = call.request.headers.getAll(HttpHeaders.IfNoneMatch).orEmpty().joinToString(",")
        if (validators.trim() == "*" ||
            etagList.matches(validators) &&
            entityTag.findAll(validators).any { it.value.removePrefix("W/") == etag }
        ) {
            call.respond(HttpStatusCode.NotModified)
        } else {
            call.respondBytes(bytes, contentType)
        }
    }
    options(path) {
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.AccessControlAllowMethods, "GET")
        call.response.header(HttpHeaders.AccessControlAllowHeaders, "Content-Type, If-None-Match")
        call.respond(HttpStatusCode.NoContent)
    }
}

private val entityTag = Regex("""(?:W/)?"[\x21\x23-\x7e\x80-\xff]*"""")
private val etagList = Regex("""\s*$entityTag(?:\s*,\s*$entityTag)*\s*""")

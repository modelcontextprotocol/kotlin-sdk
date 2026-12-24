@file:OptIn(ExperimentalSerializationApi::class)

package io.modelcontextprotocol.kotlin.sdk.types

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@ExperimentalMcpApi
public const val SKILLS_EXTENSION_ID: String = "io.modelcontextprotocol/skills"

/** A file of a skill with the digest and size of its content. */
@ExperimentalMcpApi
@Serializable
public data class SkillResource(val uri: String, val digest: String, val size: Long)

/** The files of a [Skill]. */
@ExperimentalMcpApi
@Serializable(with = SkillResourcesSerializer::class)
public sealed interface SkillResources {
    /** Every file of the skill. */
    public data class Manifest(val files: List<SkillResource>) : SkillResources

    /** The skill's content is generated, so it has no stable digests. */
    public data object Dynamic : SkillResources
}

/** A skill as `skills/list` and `skills/get` describe it. */
@ExperimentalMcpApi
@Serializable
public data class Skill(
    val uri: String,
    val frontmatter: JsonObject,
    val resources: SkillResources,
    @SerialName("_meta")
    override val meta: JsonObject? = null,
) : WithMeta

// ============================================================================
// skills/list
// ============================================================================

/** Sent from the client to list the skills the server serves. */
@ExperimentalMcpApi
@Serializable
public data class ListSkillsRequest(override val params: PaginatedRequestParams? = null) :
    ClientRequest,
    PaginatedRequest {
    @EncodeDefault
    override val method: Method = Method.Defined.SkillsList
}

/**
 * The server's response to a [ListSkillsRequest].
 *
 * @throws IllegalArgumentException if [ttlMs] is negative
 */
@ExperimentalMcpApi
@Serializable
public data class ListSkillsResult(
    val skills: List<Skill>,
    override val nextCursor: String? = null,
    val resultType: String = COMPLETE_RESULT_TYPE,
    @Serializable(with = TtlMsSerializer::class)
    override val ttlMs: Long = 0,
    override val cacheScope: CacheScope = CacheScope.Private,
    @SerialName("_meta")
    override val meta: ResultMeta? = null,
) : ServerResult,
    PaginatedResult,
    CacheableResult {
    init {
        require(ttlMs >= 0) { "ttlMs must be non-negative, but was $ttlMs" }
    }
}

// ============================================================================
// skills/get
// ============================================================================

/** Sent from the client to get a skill by the URI of its `SKILL.md`. */
@ExperimentalMcpApi
@Serializable
public data class GetSkillRequest(override val params: GetSkillRequestParams) : ClientRequest {
    @EncodeDefault
    override val method: Method = Method.Defined.SkillsGet
}

/** Parameters for a `skills/get` request. */
@ExperimentalMcpApi
@Serializable
public data class GetSkillRequestParams(
    val uri: String,
    @SerialName("_meta")
    override val meta: RequestMeta? = null,
) : RequestParams

/**
 * The server's response to a [GetSkillRequest].
 *
 * @throws IllegalArgumentException if [ttlMs] is negative
 */
@ExperimentalMcpApi
@Serializable
public data class GetSkillResult(
    val skill: Skill,
    val resultType: String = COMPLETE_RESULT_TYPE,
    @Serializable(with = TtlMsSerializer::class)
    override val ttlMs: Long = 0,
    override val cacheScope: CacheScope = CacheScope.Private,
    @SerialName("_meta")
    override val meta: ResultMeta? = null,
) : ServerResult,
    CacheableResult {
    init {
        require(ttlMs >= 0) { "ttlMs must be non-negative, but was $ttlMs" }
    }
}

// ============================================================================
// resources/directory/read
// ============================================================================

/** Sent from the client to list the direct children of a directory resource. */
@ExperimentalMcpApi
@Serializable
public data class ReadResourceDirectoryRequest(override val params: ReadResourceDirectoryRequestParams) :
    ClientRequest {
    @EncodeDefault
    override val method: Method = Method.Defined.ResourcesDirectoryRead
}

/** Parameters for a `resources/directory/read` request. */
@ExperimentalMcpApi
@Serializable
public data class ReadResourceDirectoryRequestParams(
    val uri: String,
    val cursor: String? = null,
    @SerialName("_meta")
    override val meta: RequestMeta? = null,
) : RequestParams

/**
 * The server's response to a [ReadResourceDirectoryRequest].
 *
 * @throws IllegalArgumentException if [ttlMs] is negative
 */
@ExperimentalMcpApi
@Serializable
public data class ReadResourceDirectoryResult(
    val resources: List<Resource>,
    override val nextCursor: String? = null,
    val resultType: String = COMPLETE_RESULT_TYPE,
    @Serializable(with = TtlMsSerializer::class)
    override val ttlMs: Long = 0,
    override val cacheScope: CacheScope = CacheScope.Private,
    @SerialName("_meta")
    override val meta: ResultMeta? = null,
) : ServerResult,
    PaginatedResult,
    CacheableResult {
    init {
        require(ttlMs >= 0) { "ttlMs must be non-negative, but was $ttlMs" }
    }
}

private const val DYNAMIC_RESOURCES = "dynamic"

@OptIn(ExperimentalMcpApi::class)
internal object SkillResourcesSerializer : KSerializer<SkillResources> {
    private val filesSerializer = ListSerializer(SkillResource.serializer())

    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: SkillResources) {
        when (value) {
            is SkillResources.Manifest -> encoder.encodeSerializableValue(filesSerializer, value.files)
            SkillResources.Dynamic -> encoder.encodeString(DYNAMIC_RESOURCES)
        }
    }

    override fun deserialize(decoder: Decoder): SkillResources {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("SkillResourcesSerializer requires a Json decoder")
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            is JsonArray -> SkillResources.Manifest(jsonDecoder.json.decodeFromJsonElement(filesSerializer, element))
            JsonPrimitive(DYNAMIC_RESOURCES) -> SkillResources.Dynamic
            else -> throw SerializationException("Skill resources must be an array or \"dynamic\", got $element")
        }
    }
}

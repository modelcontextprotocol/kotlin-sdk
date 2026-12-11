package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceDirectoryRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceDirectoryRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceDirectoryResult
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.SKILLS_EXTENSION_ID
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SkillResource
import io.modelcontextprotocol.kotlin.sdk.types.SkillResources
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import kotlin.io.encoding.Base64

private const val SKILL_URI = "skill://acme/billing/refunds/SKILL.md"
private const val LOGO_URI = "skill://acme/billing/refunds/assets/logo.png"

@OptIn(ExperimentalMcpApi::class)
class ServerSkillsTest : AbstractServerFeaturesTest() {

    private val skillMd = skillMd("refunds")
    private val logo = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
    private val frontmatter = frontmatter("refunds")
    private val skillMdResource =
        Resource(SKILL_URI, "refunds", "Handle refunds", "text/markdown", skillMd.size.toLong())

    override fun getServerCapabilities(): ServerCapabilities = ServerCapabilities(
        resources = ServerCapabilities.Resources(),
        extensions = mapOf(SKILLS_EXTENSION_ID to buildJsonObject { put("directoryRead", true) }),
    )

    private fun frontmatter(name: String): JsonObject = buildJsonObject {
        put("name", name)
        put("description", "Handle refunds")
        putJsonObject("metadata") { put("team", "billing") }
    }

    private fun skillMd(name: String): ByteArray =
        "---\nname: $name\ndescription: Handle refunds\nmetadata:\n  team: billing\n---\n".encodeToByteArray()

    private fun addRefunds() {
        server.addSkill(SKILL_URI, frontmatter, mapOf("SKILL.md" to skillMd, "assets/logo.png" to logo))
    }

    private fun digest(bytes: ByteArray): String =
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private suspend fun readDirectory(uri: String): ReadResourceDirectoryResult =
        client.readResourceDirectory(ReadResourceDirectoryRequest(ReadResourceDirectoryRequestParams(uri)))

    @Test
    fun `listSkills should give each file of a skill with its digest and size`() = runTest {
        addRefunds()

        val skill = client.listSkills().skills.single()

        skill.uri shouldBe SKILL_URI
        skill.frontmatter shouldBe frontmatter
        skill.resources shouldBe SkillResources.Manifest(
            listOf(
                SkillResource(SKILL_URI, digest(skillMd), skillMd.size.toLong()),
                SkillResource(LOGO_URI, digest(logo), logo.size.toLong()),
            ),
        )
    }

    @Test
    fun `getSkill should answer for a registered skill and refuse an unknown one`() = runTest {
        addRefunds()

        client.getSkill(GetSkillRequest(GetSkillRequestParams(SKILL_URI))).skill shouldBe
            client.listSkills().skills.single()
        val error = shouldThrow<McpException> {
            client.getSkill(GetSkillRequest(GetSkillRequestParams("skill://other/SKILL.md")))
        }
        error.code shouldBe RPCError.ErrorCode.INVALID_PARAMS
    }

    @Test
    fun `readResource should serve skill files as text or as blob`() = runTest {
        addRefunds()

        client.readResource(ReadResourceRequest(ReadResourceRequestParams(SKILL_URI))).contents shouldBe
            listOf(TextResourceContents(skillMd.decodeToString(), SKILL_URI, "text/markdown"))
        client.readResource(ReadResourceRequest(ReadResourceRequestParams(LOGO_URI))).contents shouldBe
            listOf(BlobResourceContents(Base64.encode(logo), LOGO_URI))
    }

    @Test
    fun `listResources should list SKILL md with the name and description of its frontmatter`() = runTest {
        addRefunds()

        client.listResources().resources shouldBe listOf(skillMdResource)
    }

    @Test
    fun `readResourceDirectory should list directories up to the authority and refuse other URIs`() = runTest {
        addRefunds()

        readDirectory("skill://acme/billing/refunds").resources shouldBe listOf(
            skillMdResource,
            Resource("skill://acme/billing/refunds/assets", "assets", mimeType = "inode/directory"),
        )
        readDirectory("skill://acme/billing/refunds/assets").resources shouldBe
            listOf(Resource(LOGO_URI, "logo.png", size = logo.size.toLong()))
        readDirectory("skill://acme").resources shouldBe
            listOf(Resource("skill://acme/billing", "billing", mimeType = "inode/directory"))
        listOf(LOGO_URI, "skill://acme/billing/").forEach { uri ->
            withClue(uri) {
                shouldThrow<McpException> { readDirectory(uri) }.code shouldBe RPCError.ErrorCode.INVALID_PARAMS
            }
        }
    }

    @Test
    fun `addSkill should refuse a skill that breaks the extension rules`() {
        val files = mapOf("SKILL.md" to skillMd)
        val violations = mapOf<String, () -> Unit>(
            "not a SKILL.md URI" to { server.addSkill("skill://refunds/README.md", frontmatter, files) },
            "name not the last path segment" to { server.addSkill("skill://returns/SKILL.md", frontmatter, files) },
            "name breaks the naming rules" to {
                server.addSkill("skill://Refunds/SKILL.md", frontmatter("Refunds"), files)
            },
            "no description" to {
                server.addSkill("skill://refunds/SKILL.md", buildJsonObject { put("name", "refunds") }, files)
            },
            "no SKILL.md" to { server.addSkill("skill://refunds/SKILL.md", frontmatter, mapOf("a.md" to skillMd)) },
            "dot segment" to
                { server.addSkill("skill://refunds/SKILL.md", frontmatter, files + ("../a.md" to skillMd)) },
            "no authority" to { server.addSkill("skill:/refunds/SKILL.md", frontmatter, files) },
            "no scheme" to { server.addSkill("://refunds/SKILL.md", frontmatter, files) },
            "query" to { server.addSkill("skill://acme?scope=x/refunds/SKILL.md", frontmatter, files) },
            "file and directory at one path" to {
                server.addSkill("skill://refunds/SKILL.md", frontmatter, files + ("a" to skillMd) + ("a/b" to skillMd))
            },
        )

        violations.forEach { (violation, add) ->
            withClue(violation) { shouldThrow<IllegalArgumentException> { add() } }
        }
    }

    @Test
    fun `addSkill should let a nested skill share a file only with the same content`() {
        addRefunds()
        val billing = "skill://acme/billing/SKILL.md"
        val files = mapOf("SKILL.md" to skillMd("billing"), "refunds/assets/logo.png" to logo)

        shouldThrow<IllegalArgumentException> {
            server.addSkill(billing, frontmatter("billing"), files + ("refunds/SKILL.md" to logo))
        }
        server.addSkill(billing, frontmatter("billing"), files + ("refunds/SKILL.md" to skillMd))
    }

    @Test
    fun `a resource and a skill file should not share a URI`() {
        addRefunds()
        val notes = "skill://notes/SKILL.md"
        server.addResource(notes, "notes", "Notes") { ReadResourceResult(emptyList()) }
        val logoResource = RegisteredResource(Resource(LOGO_URI, "logo")) { ReadResourceResult(emptyList()) }

        shouldThrow<IllegalArgumentException> {
            server.addResource(LOGO_URI, "logo", "Logo") { ReadResourceResult(emptyList()) }
        }
        shouldThrow<IllegalArgumentException> { server.addResources(listOf(logoResource)) }
        shouldThrow<IllegalArgumentException> {
            server.addSkill(notes, frontmatter("notes"), mapOf("SKILL.md" to skillMd("notes")))
        }
    }

    @Test
    fun `skill file URIs should be percent-encoded`() = runTest {
        server.addSkill(SKILL_URI, frontmatter, mapOf("SKILL.md" to skillMd, "my notes/#1.md" to logo))
        val uri = "skill://acme/billing/refunds/my%20notes/%231.md"

        val manifest = client.listSkills().skills.single().resources.shouldBeInstanceOf<SkillResources.Manifest>()
        manifest.files.map { it.uri } shouldContain uri
        client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri))).contents.single().uri shouldBe uri
    }

    @Test
    fun `skills should need the extension and the resources capability`() {
        shouldThrow<IllegalArgumentException> {
            ServerOptions(ServerCapabilities(extensions = mapOf(SKILLS_EXTENSION_ID to EmptyJsonObject)))
        }
        val withoutSkills = Server(
            Implementation(name = "test server", version = "1.0"),
            ServerOptions(ServerCapabilities(resources = ServerCapabilities.Resources())),
        )
        shouldThrow<IllegalStateException> {
            withoutSkills.addSkill(SKILL_URI, frontmatter, mapOf("SKILL.md" to skillMd))
        }
    }
}

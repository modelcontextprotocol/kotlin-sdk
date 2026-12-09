package io.modelcontextprotocol.kotlin.sdk.types

import io.kotest.assertions.json.shouldEqualJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import kotlinx.serialization.SerializationException
import kotlin.test.Test

@OptIn(ExperimentalMcpApi::class)
class SkillsTest {

    @Test
    fun `skill resources should travel as an array of files or the string dynamic`() {
        val manifest = SkillResources.Manifest(listOf(SkillResource("skill://a/SKILL.md", "sha256:00", 1)))
        val manifestJson = """[{"uri": "skill://a/SKILL.md", "digest": "sha256:00", "size": 1}]"""

        McpJson.encodeToString<SkillResources>(manifest) shouldEqualJson manifestJson
        McpJson.decodeFromString<SkillResources>(manifestJson) shouldBe manifest
        McpJson.encodeToString<SkillResources>(SkillResources.Dynamic) shouldBe "\"dynamic\""
        McpJson.decodeFromString<SkillResources>("\"dynamic\"") shouldBe SkillResources.Dynamic
    }

    @Test
    fun `skill resources of any other shape should be refused`() {
        listOf("\"static\"", "null").forEach { wire ->
            shouldThrow<SerializationException> { McpJson.decodeFromString<SkillResources>(wire) }
        }
    }

    @Test
    fun `skills list and get results should read back through ServerResult`() {
        val skill = Skill("skill://a/SKILL.md", EmptyJsonObject, SkillResources.Dynamic)

        listOf(ListSkillsResult(listOf(skill)), GetSkillResult(skill)).forEach { result ->
            McpJson.decodeFromString<ServerResult>(McpJson.encodeToString<ServerResult>(result)) shouldBe result
        }
    }
}

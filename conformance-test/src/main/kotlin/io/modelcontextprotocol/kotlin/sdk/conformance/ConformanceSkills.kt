package io.modelcontextprotocol.kotlin.sdk.conformance

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

@OptIn(ExperimentalMcpApi::class)
fun Server.registerConformanceSkills() {
    addSkill(
        uri = "skill://pdf-processing/SKILL.md",
        frontmatter = buildJsonObject {
            put("name", "pdf-processing")
            put("description", "Extract, fill, and assemble PDF documents.")
            putJsonObject("metadata") { put("author", "mcp-conformance") }
        },
        files = mapOf(
            "SKILL.md" to """
                |---
                |name: pdf-processing
                |description: Extract, fill, and assemble PDF documents.
                |metadata:
                |  author: mcp-conformance
                |---
                |# PDF processing
                |
                |Read references/FORMS.md before filling a form.
                |
            """.trimMargin(),
            "references/FORMS.md" to "# Forms\n\nFill the fields from top to bottom.\n",
            "scripts/extract.py" to "print(\"extract\")\n",
        ).mapValues { (_, text) -> text.encodeToByteArray() },
    )
    addSkill(
        uri = "skill://acme/billing/refunds/SKILL.md",
        frontmatter = buildJsonObject {
            put("name", "refunds")
            put("description", "Process customer refunds.")
        },
        files = mapOf(
            "SKILL.md" to "---\nname: refunds\ndescription: Process customer refunds.\n---\n# Refunds\n",
            "templates/refund-email.md" to "Your refund is on its way.\n",
        ).mapValues { (_, text) -> text.encodeToByteArray() },
    )
}

package io.modelcontextprotocol.kotlin.sdk.types

import io.kotest.assertions.json.shouldEqualJson
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertIs

class InputRequiredTest {

    @Test
    fun `an input-required result should read and write every kind of request`() {
        val wire = """
            {
              "resultType": "input_required",
              "inputRequests": {
                "github_login": {
                  "method": "elicitation/create",
                  "params": {
                    "mode": "form",
                    "message": "Please provide your GitHub username",
                    "requestedSchema": {
                      "type": "object",
                      "properties": {"name": {"type": "string"}},
                      "required": ["name"]
                    }
                  }
                },
                "api_key": {
                  "method": "elicitation/create",
                  "params": {
                    "mode": "url",
                    "url": "https://mcp.example.com/ui/set_api_key",
                    "message": "Please provide your API key to continue."
                  }
                },
                "capital_of_france": {
                  "method": "sampling/createMessage",
                  "params": {
                    "messages": [
                      {"role": "user", "content": {"type": "text", "text": "What is the capital of France?"}}
                    ],
                    "maxTokens": 100
                  }
                },
                "roots": {"method": "roots/list"}
              },
              "requestState": "eyJsb2NhdGlvbiI6Ik5ldyBZb3JrIn0"
            }
        """.trimIndent()

        val result = assertIs<InputRequiredResult>(McpJson.decodeFromString<RequestResult>(wire))

        assertIs<ElicitRequest>(result.inputRequests?.get("github_login"))
        assertIs<ElicitRequest>(result.inputRequests?.get("api_key"))
        assertIs<CreateMessageRequest>(result.inputRequests?.get("capital_of_france"))
        assertIs<ListRootsRequest>(result.inputRequests?.get("roots"))
        McpJson.encodeToString<RequestResult>(result) shouldEqualJson wire
    }

    @Test
    fun `input responses should be sent without a result type`() {
        val params = CallToolRequestParams(
            name = "deploy",
            inputResponses = mapOf(
                "github_login" to ElicitResult(
                    action = ElicitResult.Action.Accept,
                    content = buildJsonObject { put("name", "octocat") },
                ),
                "capital_of_france" to CreateMessageResult(
                    role = Role.Assistant,
                    content = TextContent("The capital of France is Paris."),
                    model = "test-model",
                ),
                "roots" to ListRootsResult(listOf(Root("file:///home/user"))),
            ),
            requestState = "abc",
        )

        val wire = McpJson.encodeToString(params)

        wire shouldEqualJson """
            {
              "name": "deploy",
              "inputResponses": {
                "github_login": {"action": "accept", "content": {"name": "octocat"}},
                "capital_of_france": {
                  "role": "assistant",
                  "content": {"type": "text", "text": "The capital of France is Paris."},
                  "model": "test-model"
                },
                "roots": {"roots": [{"uri": "file:///home/user"}]}
              },
              "requestState": "abc"
            }
        """.trimIndent()
        McpJson.decodeFromString<CallToolRequestParams>(wire) shouldBe params
    }

    @Test
    fun `input responses of an unknown shape should be ignored`() {
        val wire = """
            {
              "name": "deploy",
              "inputResponses": {
                "known": {"action": "decline"},
                "unknown": {"foo": 1},
                "wrapped": {"method": "roots/list", "result": {"roots": []}},
                "number": 1
              }
            }
        """.trimIndent()

        val params = McpJson.decodeFromString<CallToolRequestParams>(wire)

        params.inputResponses shouldBe mapOf("known" to ElicitResult(ElicitResult.Action.Decline))
    }
}

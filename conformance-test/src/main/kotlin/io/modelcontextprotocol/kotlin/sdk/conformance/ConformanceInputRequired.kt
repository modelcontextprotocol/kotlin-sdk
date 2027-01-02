package io.modelcontextprotocol.kotlin.sdk.conformance

import io.modelcontextprotocol.kotlin.sdk.server.InputRequiredException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.BooleanSchema
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestFormParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.InputRequiredResult
import io.modelcontextprotocol.kotlin.sdk.types.ListRootsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PrimitiveSchemaDefinition
import io.modelcontextprotocol.kotlin.sdk.types.PromptMessage
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.SamplingMessage
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.toEnvelopeOrNull
import kotlinx.serialization.json.jsonPrimitive

fun Server.registerConformanceInputRequired() {
    addTool(name = "test_input_required_result_elicitation", description = "Asks for a name") { request ->
        val answer = request.params.inputResponses?.get("user_name") as? ElicitResult
            ?: throw InputRequiredException(InputRequiredResult(mapOf("user_name" to askName())))
        text("Hello, ${answer.content?.get("name")?.jsonPrimitive?.content}!")
    }

    addTool(name = "test_input_required_result_sampling", description = "Asks for a sampling") {
        text(createMessage(sampling("What is the capital of France?")).content.toString())
    }

    addTool(name = "test_input_required_result_list_roots", description = "Asks for the roots") {
        text(listRoots().roots.joinToString { it.uri })
    }

    for (name in listOf("test_input_required_result_request_state", "test_input_required_result_tampered_state")) {
        addTool(name = name, description = "Asks for a confirmation and checks its state") { request ->
            if (request.params.requestState != "confirm") {
                val confirm = elicitation("Please confirm", "ok" to BooleanSchema())
                throw InputRequiredException(InputRequiredResult(mapOf("confirm" to confirm), "confirm"))
            }
            text("state-ok")
        }
    }

    addTool(name = "test_input_required_result_multiple_inputs", description = "Asks for three inputs at once") {
        val inputRequests = mapOf(
            "user_name" to askName(),
            "greeting" to sampling("Generate a greeting"),
            "client_roots" to ListRootsRequest(),
        )
        if (it.params.inputResponses?.keys != inputRequests.keys) {
            throw InputRequiredException(InputRequiredResult(inputRequests, "asked"))
        }
        text("Got ${it.params.inputResponses}")
    }

    addTool(name = "test_input_required_result_multi_round", description = "Asks in two rounds") { request ->
        val step1 = elicitation("Step 1: What is your name?", "name" to StringSchema())
        val step2 = elicitation("Step 2: What is your favorite color?", "color" to StringSchema())
        when (request.params.requestState) {
            null -> throw InputRequiredException(InputRequiredResult(mapOf("step1" to step1), "step1"))
            "step1" -> throw InputRequiredException(InputRequiredResult(mapOf("step2" to step2), "step2"))
            else -> text("Done")
        }
    }

    addTool(name = "test_input_required_result_capabilities", description = "Asks what the client can answer") {
        val capabilities = it.meta?.toEnvelopeOrNull()?.clientCapabilities
        if (capabilities?.elicitation != null) createElicitation(askName())
        if (capabilities?.sampling != null) createMessage(sampling("Generate a greeting"))
        text("Done")
    }

    addPrompt(name = "test_input_required_result_prompt", description = "Asks for a context") {
        val answer = createElicitation(elicitation("What context should the prompt use?", "context" to StringSchema()))
        val context = answer.content?.get("context")?.jsonPrimitive?.content
        GetPromptResult(listOf(PromptMessage(Role.User, TextContent("Use this context: $context"))))
    }
}

private fun askName() = elicitation("What is your name?", "name" to StringSchema())

private fun elicitation(message: String, property: Pair<String, PrimitiveSchemaDefinition>) = ElicitRequest(
    ElicitRequestFormParams(
        message = message,
        requestedSchema = ElicitRequestParams.RequestedSchema(
            properties = mapOf(property),
            required = listOf(property.first),
        ),
    ),
)

private fun sampling(text: String) = CreateMessageRequest(
    CreateMessageRequestParams(
        maxTokens = 100,
        messages = listOf(SamplingMessage(Role.User, TextContent(text))),
    ),
)

private fun text(text: String) = CallToolResult(listOf(TextContent(text)))

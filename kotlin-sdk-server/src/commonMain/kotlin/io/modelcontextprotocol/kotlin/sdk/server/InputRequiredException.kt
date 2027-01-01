package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.types.InputRequiredResult

/** Thrown by a tool, prompt or resource handler to run again with the client's answers to [result] and its state. */
public class InputRequiredException(public val result: InputRequiredResult) :
    Exception("Only tools/call, prompts/get and resources/read can require client input")

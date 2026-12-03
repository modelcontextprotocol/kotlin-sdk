package io.modelcontextprotocol.kotlin.sdk.internal

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.Implementation

/** Formats this [Implementation] compactly as `name@version`, for use in `toString()` output. */
@InternalMcpApi
public fun Implementation.nameAndVersion(): String = "$name@$version"

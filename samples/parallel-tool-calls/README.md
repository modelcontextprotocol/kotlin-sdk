# Parallel Tool Calls

A single MCP client calling tools concurrently against one Streamable HTTP server.

## Overview

This sample demonstrates one client, one session, and multiple tool calls in flight at the same
time. The process starts a Streamable HTTP MCP server in-process on a free local port, connects a
single client to it, and calls tools both sequentially and in parallel.

`delayed-greet` waits one second before returning, so the runtime difference is visible:

- Sequential calls wait for each other: about two seconds.
- Parallel calls overlap: about one second.

This is different from running several clients at the same time. Here there is still only one
client. No API keys or external services are needed.

## Prerequisites

- JDK 17+

## Build & Run

```shell
./gradlew run
```

Output includes:

```text
Connected to http://127.0.0.1:<port>/mcp
Tools: [delayed-greet, greet]
Sequential Alice: Hello after delay, Alice!
Sequential Bob: Hello after delay, Bob!
Parallel Alice: Hello after delay, Alice!
Parallel Bob: Hello after delay, Bob!
Sequential took ...ms
Parallel took ...ms
```

The port and the exact milliseconds vary by machine. Sequential should be close to twice the
parallel time.

Run the test:

```shell
./gradlew test
```

The test calls `greet` twice concurrently from one client and checks that the results do not mix.

## MCP Capabilities

From the **client** perspective, this sample demonstrates:

- **Tool discovery** — lists the tools exposed by the server with `listTools()`.
- **Sequential tool invocation** — one `callTool()` waits for the previous call to finish.
- **Parallel tool invocation** — two `callTool()` requests run concurrently with `async` /
  `await`, and each response is matched back to its own request.

The in-process server exposes two tools:

| Name            | Description                                                       |
|-----------------|-------------------------------------------------------------------|
| `greet`         | Returns a greeting for a given `name` immediately.                |
| `delayed-greet` | Waits briefly, then returns a greeting for a given `name`.        |

## Additional Resources

- [MCP Specification](https://modelcontextprotocol.io/specification/latest)
- [Kotlin MCP SDK](https://github.com/modelcontextprotocol/kotlin-sdk)
- [Kotlin coroutines: composing suspending functions](https://kotlinlang.org/docs/composing-suspending-functions.html)

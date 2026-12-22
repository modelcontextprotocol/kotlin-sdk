# Parallel MCP Clients

Several MCP clients working with one server at the same time, each in its own session and with its
own notification handler.

## Overview

This sample starts a small Streamable HTTP MCP server in-process on a free local port and runs three
clients against it concurrently (`coroutineScope` + `async` + `awaitAll`).

Each client has its own `Client`, transport, and MCP session, and registers its own handler for
logging notifications. All of them share one Ktor `HttpClient`. A client connects (which performs
the MCP initialization), calls the `start-notification-stream` tool, waits for the notifications the
tool sends, terminates its session, and closes.

The tool sends three logging notifications, 100 ms apart, to the session that called it, and then
returns a result. Every notification carries the name of the calling client, so the output shows that
a client receives the notifications of its own call and none of the others'.

No API keys or external services are needed.

## Prerequisites

- JDK 17+

## Build & Run

```shell
./gradlew run
```

Output (session ids differ on every run):

```text
kotlin-logging: initializing... active logger factory: Slf4jLoggerFactory
Running 3 clients concurrently against one server
client-1, session da23ebfb-9110-46b4-b69c-932caeb8c6bb
  notification: [client-1] notification 1 of 3
  notification: [client-1] notification 2 of 3
  notification: [client-1] notification 3 of 3
  result: [client-1] done, sent 3 notifications
client-2, session b90fcb3b-9d1e-4f0a-94f6-1c323f01499d
  notification: [client-2] notification 1 of 3
  notification: [client-2] notification 2 of 3
  notification: [client-2] notification 3 of 3
  result: [client-2] done, sent 3 notifications
client-3, session 15b14bd3-b51a-4391-a9a9-45b1540ff754
  notification: [client-3] notification 1 of 3
  notification: [client-3] notification 2 of 3
  notification: [client-3] notification 3 of 3
  result: [client-3] done, sent 3 notifications
3 clients, 3 sessions, 0 notifications delivered to the wrong client
```

Run the test:

```shell
./gradlew test
```

## How it works

- `runClient` in [main.kt](src/main/kotlin/io/modelcontextprotocol/sample/parallel/main.kt) is one
  client lifecycle. It takes the server URL as a parameter, so the same function runs clients
  against several different servers: pass `runClientsConcurrently` a different URL per client. Each
  server has to offer the `start-notification-stream` tool.
- A failure is not caught. The first client that fails cancels the others and its exception reaches
  the caller. The client is closed in a `finally` block either way.
- The clients run concurrently. Under `runBlocking` they share one thread and take turns whenever
  one of them waits for the network.

### How notifications reach the client

`mcpStreamableHttp` answers a tool call with a plain JSON response. Notifications sent by the tool
therefore do not come with that response. They arrive on the session's standalone SSE stream, which
the client opens right after initialization. Two things follow, and the sample accounts for both:

- The result can arrive before the last notifications. The client waits until it has received the
  number of notifications the tool sends, and fails after 5 seconds if they do not come.
- A notification sent before the client has opened its stream is lost. The tool sends its first
  notification 100 ms into the call, which leaves time for the stream to open
  ([#1262](https://github.com/modelcontextprotocol/kotlin-sdk/issues/1262)).

## MCP Capabilities

From the **client** perspective, this sample demonstrates:

- **Independent sessions** — each `Client` owns its transport and session, so clients can be
  connected, used, and closed concurrently.
- **Per-client notification handlers** — a handler set on a `Client` receives only the notifications
  of that client's session.
- **Tool invocation** — every client calls a tool and checks `isError` on the result.
- **Session termination** — a client ends its session with `terminateSession()` before closing, so
  the server does not keep it until the idle timeout.

The in-process server exposes one tool:

| Name                        | Description                                                             |
|-----------------------------|-------------------------------------------------------------------------|
| `start-notification-stream` | Sends three logging notifications naming the `caller`, then a result.   |

## Additional Resources

- [MCP Specification](https://modelcontextprotocol.io/specification/latest)
- [Kotlin MCP SDK](https://github.com/modelcontextprotocol/kotlin-sdk)
- [Kotlin coroutines: composing suspending functions](https://kotlinlang.org/docs/composing-suspending-functions.html)

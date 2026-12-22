# MCP Conformance Tests

Conformance tests for the Kotlin MCP SDK. Uses the external
[`@modelcontextprotocol/conformance`](https://www.npmjs.com/package/@modelcontextprotocol/conformance)
runner to validate compliance with the MCP specification. The handshake-era suites are pinned to **0.1.16**;
the 2026-07-28 suites to **0.2.0-alpha.12**. The Server Card scenario builds the runner from
the exact head commit of [conformance PR #605](https://github.com/modelcontextprotocol/conformance/pull/605)
until the scenario ships in a release.

## Prerequisites

- **JDK 21**
- **Node.js 22** and `npm` (for the conformance runner)
- **curl** (to poll server readiness and download the pinned runner source)

## Quick Start

Run **all** suites from the project root:

```bash
./conformance-test/run-conformance.sh all
```

## Commands

```
./conformance-test/run-conformance.sh <command> [extra-args...]
```

| Command         | What it does                                                                                  |
|-----------------|-----------------------------------------------------------------------------------------------|
| `list`          | [List scenarios available in MCP Conformance Test Framework][list-scenarios-command]          |
| `server`        | Starts the Ktor conformance server, runs the server test suite against it                     |
| `client`        | Runs the client test suite (`initialize`, `tools_call`, `elicitation`, `sse-retry`)           |
| `client-auth`   | Runs the client auth test suite (20 OAuth scenarios)                                          |
| `server-modern` | Starts the Ktor conformance server, runs the 2026-07-28 server suite against `/stateless/mcp` |
| `client-modern` | Runs every client scenario, auth included, at protocol version 2026-07-28                     |
| `server-card`   | Runs SEP-2127 Server Card conformance against `/stateless/mcp/server-card`                    |
| `all`           | Runs all six suites sequentially                                                              |

Any `[extra-args]` are forwarded to the conformance runner (e.g. `--verbose`).

## What the Script Does

1. **Builds** the module via `./gradlew :conformance-test:installDist`
2. For server suites — starts the conformance server on `localhost:3001`, polls until ready
3. Invokes `npx @modelcontextprotocol/conformance@0.1.16` (`@0.2.0-alpha.12` for `server-modern` and `client-modern`)
   with the appropriate arguments (or runs the pinned source build for `server-card`)
4. Saves results to `conformance-test/results/<command>/`
5. Cleans up the server process on exit
6. Exits non-zero if any suite fails

## Environment Variables

| Variable   | Default | Description                     |
|------------|---------|---------------------------------|
| `MCP_PORT` | `3001`  | Port for the conformance server |

## Project Structure

```
conformance-test/
├── run-conformance.sh                   # Single entry point script
├── conformance-baseline.yml             # Expected failures for known SDK limitations
├── conformance-baseline-2026-07-28.yml  # The same for the 2026-07-28 suites
└── src/main/kotlin/.../conformance/
    ├── ConformanceServer.kt      # Ktor server entry point (StreamableHTTP on /mcp, stateless on /stateless/mcp)
    ├── ConformanceClient.kt      # Scenario-based client entry point (MCP_CONFORMANCE_SCENARIO routing)
    ├── ConformanceTools.kt       # 23 tool registrations
    ├── ConformanceResources.kt   # 5 resource registrations (static, binary, template, watched, dynamic)
    ├── ConformancePrompts.kt     # 5 prompt registrations (simple, args, image, embedded, dynamic)
    ├── ConformanceCompletions.kt # completion/complete handler
    ├── InMemoryEventStore.kt     # EventStore impl for SSE resumability (SEP-1699)
    └── auth/                     # OAuth client for 30 auth scenarios
        ├── registration.kt       # Scenario handler registration
        ├── utils.kt              # Shared utilities: JSON instance, constants, extractOrigin()
        ├── discovery.kt          # Protected Resource Metadata + AS Metadata discovery
        ├── pkce.kt               # PKCE code verifier/challenge generation + AS capability check
        ├── tokenExchange.kt      # Token endpoint interaction (exchange code, error handling)
        ├── authCodeFlow.kt       # Main Authorization Code flow handler (runAuthClient + interceptor)
        ├── scopeHandling.kt      # Scope selection strategy + step-up 403 handling
        ├── clientRegistration.kt # Client registration logic (pre-reg, CIMD, dynamic)
        ├── JWTScenario.kt              # Client Credentials JWT scenario
        ├── basicScenario.kt            # Client Credentials Basic scenario
        └── crossAppAccessScenario.kt   # Cross-App Access (SEP-990) scenario
```

## Test Suites

### Server Suite

Tests the conformance server against all server scenarios:

| Category    | Scenarios                                                                                                                           |
|-------------|-------------------------------------------------------------------------------------------------------------------------------------|
| Lifecycle   | initialize, ping                                                                                                                    |
| Tools       | text, image, audio, embedded, multiple, progress, logging, error, sampling, elicitation, dynamic, reconnection, JSON Schema 2020-12 |
| Resources   | list, read-text, read-binary, templates, subscribe, dynamic                                                                         |
| Prompts     | simple, with-args, with-image, with-embedded-resource, dynamic                                                                      |
| Completions | complete                                                                                                                            |
| Security    | DNS rebinding protection                                                                                                            |

### Client Core Suite

| Scenario                              | Description                                   |
|---------------------------------------|-----------------------------------------------|
| `initialize`                          | Connect, list tools, close                    |
| `tools_call`                          | Connect, call `add_numbers(a=5, b=3)`, close  |
| `elicitation-sep1034-client-defaults` | Elicitation with `applyDefaults` capability   |
| `sse-retry`                           | Call `test_reconnection`, verify reconnection |

### Client Auth Suite

17 OAuth Authorization Code scenarios + 2 Client Credentials scenarios (`jwt`, `basic`) + 1 Cross-App Access scenario = 20 total.

> [!NOTE]
> Auth scenarios are implemented using Ktor's `HttpClient` plugins (`HttpSend` interceptor,
> `ktor-client-auth`) as a standalone OAuth client. They do not use the SDK's built-in auth support.

### 2026-07-28 Suites

`server-modern` and `client-modern` run every scenario that applies at protocol version 2026-07-28
(`--suite all --spec-version 2026-07-28`).

The server suite targets `/stateless/mcp`, served by `mcpStatelessStreamableHttp`, which answers both
request-scoped and handshake-era requests; `/mcp` stays handshake-era only.

When the runner sets `MCP_CONFORMANCE_PROTOCOL_VERSION` to a 2026-07-28 version, the client connects with
`server/discover` (`VersionNegotiationMode.Auto`) instead of `initialize`. Scenarios this revision adds:

| Scenario                                      | Description                                                         |
|-----------------------------------------------|---------------------------------------------------------------------|
| `request-metadata`                            | `_meta` envelope and `MCP-Protocol-Version` header on every request |
| `http-standard-headers`                       | `Mcp-Method` and `Mcp-Name` headers                                 |
| `http-custom-headers`                         | `x-mcp-header` parameters mirrored into `Mcp-Param-*` headers       |
| `http-invalid-tool-headers`                   | Tools with an invalid `x-mcp-header` are excluded                   |
| `json-schema-ref-no-deref`                    | A network `$ref` in a tool schema is not fetched                    |
| `json-schema-2020-12-preservation`            | JSON Schema 2020-12 keywords survive `tools/list`                   |
| `sep-2322-client-request-state`               | Multi round-trip results: `requestState` echo and retry             |
| `auth/iss-*`, `auth/metadata-issuer-mismatch` | RFC 9207 `iss` parameter and RFC 8414 issuer validation             |
| `auth/offline-access-*`                       | `offline_access` scope (SEP-2207)                                   |
| `auth/authorization-server-migration`         | A new authorization server after a 401 gets a new registration      |

## Known SDK Limitations

Scenarios, expected to fail due to current SDK limitations, are tracked in 
[`conformance-baseline.yml`](conformance-baseline.yml) and, for the 2026-07-28 suites,
[`conformance-baseline-2026-07-28.yml`](conformance-baseline-2026-07-28.yml).
These failures reveal SDK gaps and are intentionally not fixed in this module.

[list-scenarios-command]: https://github.com/modelcontextprotocol/conformance/tree/main?tab=readme-ov-file#list-available-scenarios

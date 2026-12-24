# Roadmap

This file covers the plan up to 1.0 and which parts of the MCP specification the SDK supports. It doesn't track
individual tasks: those live in the [milestones][milestones], the [issue tracker][issues] and the spec boards below.

## Specification support

Spec revisions are tracked on cross-SDK project boards, with one item per spec component.

- [2025-11-25][board-2025-11-25] is implemented except for authorization. The SDK also negotiates 2025-06-18,
  2025-03-26 and 2024-11-05.
- [2026-07-28][board-2026-07-28] is in progress. The older revisions stay, so the SDK will work both with peers that
  use the `initialize` handshake and with stateless ones.

The [conformance suite][conformance] runs in [CI][conformance-ci] on every pull request. Known failures are listed in
[`conformance-test/conformance-baseline.yml`](conformance-test/conformance-baseline.yml).

## Path to 1.0

1.0 will be the first stable release. Until then, breaking changes ship in 0.x minor releases, grouped by topic, and
each release's [notes][releases] list them. Every release has a [milestone][milestones] without a due date and ships
when the milestone is done.

Planned before 1.0:

- MCP 2026-07-28: the stateless protocol, `server/discover`, `subscriptions/listen`, cache hints, and multi round-trip
  requests for roots, sampling and elicitation.
- A handler context based on context parameters, and suspending callbacks.
- A smaller, reviewed public API and cleaned-up protocol types.
- Ktor integration in separate client and server modules. Core, client and server will no longer depend on Ktor.
- Extension negotiation, and the Skills, Tasks and MCP Apps extensions.
- JSON Schema 2020-12 for tool schemas.
- OAuth for clients and servers in a new module.

The API is frozen at the first release candidate; after that, 1.0 adds documentation, samples and a BOM, without API
changes. In 1.0, the core, client, server, Ktor and testing modules are stable. The auth module and the extension
APIs stay `@ExperimentalMcpApi` until their specs and APIs settle. No SDK tier requires extensions.

## SDK tier

The SDK's current tier is listed on the [SDKs page][sdks]. The 1.0 work is aimed at the [Tier 1][sdk-tiers]
requirements: a stable release, full conformance on every supported revision, and documentation with examples for
every non-experimental feature.

## Deprecated and not planned

- Roots, sampling and logging are deprecated in 2026-07-28 (SEP-2577). They keep working in the SDK, and their APIs
  will be marked deprecated.
- The HTTP+SSE transport, deprecated by the spec since 2025-03-26, will be removed before 1.0. Use Streamable HTTP.
- Task handling for the in-core tasks of 2025-11-25 is not planned. Their protocol types stay, and the Tasks
  extension (SEP-2663) takes over.
- The client doesn't send JSON-RPC batches. Batching was removed from the spec in 2025-06-18.

## After 1.0

The remaining authorization SEPs land before the auth module is declared stable. The client credentials and
enterprise-managed authorization extensions come after 1.0.

[milestones]: https://github.com/modelcontextprotocol/kotlin-sdk/milestones
[releases]: https://github.com/modelcontextprotocol/kotlin-sdk/releases
[issues]: https://github.com/modelcontextprotocol/kotlin-sdk/issues
[board-2025-11-25]: https://github.com/orgs/modelcontextprotocol/projects/26
[board-2026-07-28]: https://github.com/orgs/modelcontextprotocol/projects/41
[conformance]: https://github.com/modelcontextprotocol/conformance
[conformance-ci]: https://github.com/modelcontextprotocol/kotlin-sdk/actions/workflows/conformance.yml
[sdks]: https://modelcontextprotocol.io/docs/sdk
[sdk-tiers]: https://modelcontextprotocol.io/community/sdk-tiers

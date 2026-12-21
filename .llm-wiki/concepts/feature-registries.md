---
title: Feature registries
tags: [concept, tools, resources, prompts, completions, subscriptions]
sources: [tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/, tachyon-core/src/main/java/dev/tachyonmcp/core/server/handlers/, tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/, tachyon-core/src/main/java/dev/tachyonmcp/core/server/DefaultTachyonServer.java, tachyon-core/src/main/java/dev/tachyonmcp/core/protocol/mcp/v2026_07_28/codecs/McpResponseMapper.java, extensions/tachyon-extensions-tasks/src/main/java/dev/tachyonmcp/extensions/tasks/McpTaskBinding.java]
updated: 2026-12-21
commit: cdaa9438
---

# 🧰 Feature registries

Verdict: each MCP feature = public façade in `tachyon-api` (`Tools`, `Resources`, `Prompts`, `Completions`, `Tasks`) + `Default*Registry` in core + static `*MethodHandlers.register(map, …)` JSON-RPC adapters. Sync fn wrapped into async fn at registration; dispatch always async. Registries are live — register/unregister after `start()` fires `list_changed`.

## 📋 Registration API shape

`TachyonServer.annotations(...)` (see [[declarative-configuration]]) feeds annotated objects into these same registries with configured codecs, after construction ([DefaultTachyonServer#annotations](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/DefaultTachyonServer.java)). Used by Spring after singleton initialization; [[spring-boot]].

Rule set lives in `../../specs/guidance.md` (AGENTS.md mandates reading it before changing SAMs/registry names). Observed in code:

| Façade | Sync SAM | Async SAM | Extras | Proof |
|---|---|---|---|---|
| [Tools](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/tools/Tools.java) | [ToolFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/tools/ToolFn.java) (throws) | [AsyncToolFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/tools/AsyncToolFn.java) | typed `register(Class<I>,Class<O>, …, TypedToolFn)` auto-generates schemas via `JsonSchema.generate` | [Tools](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/tools/Tools.java) |
| [Resources](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/resources/Resources.java) | [ResourceFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/resources/ResourceFn.java) | [AsyncResourceFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/resources/AsyncResourceFn.java) | templates, `unregisterByUri`, `findByUri`, `notifyResourceUpdated` | [Resources](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/resources/Resources.java) |
| [Prompts](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/prompts/Prompts.java) | [PromptFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/prompts/PromptFn.java) | [AsyncPromptFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/prompts/AsyncPromptFn.java) | static `List<PromptMessage>` overload | [Prompts](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/prompts/Prompts.java) |
| [Completions](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/completions/Completions.java) | [CompletionFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/completions/CompletionFn.java) | [AsyncCompletionFn](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/completions/AsyncCompletionFn.java) | keyed by prompt name or uri/template | [Completions](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/completions/Completions.java) |

All: `register(Descriptor, fn)` + `register(Consumer<Descriptor.Builder>, fn)`, `unregister(name)`, `find(name)`, `descriptors()` (name-sorted).

Sync adapters assert VT: `HandlerFutures.assumeVirtualThread()` (Java `assert`) e.g. [DefaultToolRegistry#register](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/tools/DefaultToolRegistry.java), `AbstractToolHandler.handle` guardrail [AbstractToolHandler#handle](../../tachyon-api/src/main/java/dev/tachyonmcp/api/server/features/tools/AbstractToolHandler.java).

## 🗃️ Registries

| Registry | Storage | Notes | Proof |
|---|---|---|---|
| `AbstractRegistry<D,R>` | `ConcurrentHashMap` by name + `ChangeSupport` | `addItem` replaces; `list(limit,cursor,filter)` name-sorted | `AbstractRegistry` |
| `DefaultToolRegistry` | extends above | name `[a-zA-Z0-9_\-./]+` ≤64 (SEP-986); input schema root `type: object`; output schema object; `x-mcp-header` rules; desc > 2048 warn | `DefaultToolRegistry` |
| `DefaultPromptRegistry` | extends above | | `DefaultPromptRegistry#registerAsync` |
| `DefaultResourceRegistry` | immutable `Index(byUri)` swapped under `ReentrantLock` (volatile read) + templates CHM + subscriptions CHM | **URI = identity**; same URI other name ⇒ IAE; cursor key = b64(name)+b64(uri); template dup name ⇒ IAE | `Index` |
| `DefaultCompletionRegistry` | 2 CHMs; writes under one lock | no change events | `DefaultCompletionRegistry` |

Mode `OFF` ⇒ registration silently skipped (debug log) in every registry.

Tool registration also refuses what could never work, with `IllegalStateException` (so a late `server.tools().register` fails the same way as a builder one): `taskSupport` without a tasks runtime, and `ToolDescriptor#requiredScopes` on a server whose `SecurityConfig.Authentication` is `Disabled` (`DefaultToolRegistry#register`; the constructor takes `authenticated`). `requiredScopes` is server-side policy: `McpToolMapper`s do not map it, so `tools/list` never shows it; `ToolsCallHandler` enforces it → [[authentication]].

## 🎚️ Capability resolution

`DefaultTachyonServer.resolveCapabilities` `DefaultTachyonServer`:
- `Mode.ON` ⇒ advertise; `OFF` ⇒ no; `AUTO` ⇒ advertise iff registry non-empty (computed **per request**, so post-start registrations show up).
- `tasks` advertised if enabled **or** any tool `taskSupport ∉ {null, FORBIDDEN}`.
- `logging` plain boolean; `logging/setLevel` handler only registered when true `DefaultTachyonServer#registerDefaults`.
- `listChanged` flags → `setupChangeListeners` broadcast `notifications/*/list_changed` to ACTIVE sessions **and** push to `subscriptions/listen` streams `DefaultTachyonServer#host`.

## 👁️ Visibility

One check, `Visibility#of(DispatchContext, ServerFeature.Descriptor)`: the feature's extension is negotiated AND `DispatchContext#accessPolicy` permits it to the caller. Lists pass `Visibility#to(context)` to `AbstractRegistry#list` / `DefaultResourceRegistry#list` (filtered before `Pagination#paginate`, so pages stay full and cursors stable). Named paths (`tools/call`, `prompts/get`, `resources/read` with `DefaultResourceRegistry#authorize`, `completion/complete`, `resources/subscribe`, the 2026 `resourceSubscriptions` topic via `DefaultResourceRegistry#mayDeliver`) answer a hidden feature exactly like an unknown one → [[authentication]].

## 📄 Pagination

`Pagination.paginate(sorted, limit, cursor, key)` `Pagination#paginate`: cursor = key of last item of previous page; unknown cursor ⇒ `cursorValid=false` ⇒ `invalidParams("Invalid cursor")`. Default page size 50 (`Pagination#DEFAULT_PAGE_SIZE`), overridable per feature (`FeatureConfig.pageSize`). `resources/templates/list` not paginated (any cursor ⇒ invalid) `ResourcesTemplatesListHandler#handle`.

## 🛠️ `tools/call` specifics

`ToolMethodHandlers.ToolsCallHandler` `ToolsCallHandler`:
- Unknown or extension-disabled tool ⇒ `invalidParams("Unknown tool: …")` (hides extension tools).
- Input schema violations ⇒ invalid params with joined errors (`<path>: <message>`, no prefix at root) [SchemaValidationError#join](../../tachyon-api/src/main/java/dev/tachyonmcp/api/json/SchemaValidationError.java).
- Emits DEBUG log `tachyon.tools` started/completed (visible only if log level permits) `ToolsCallHandler#sendLogging`.
- `ToolResult` sealed: `Success | Error | InputRequired | Task` `ToolResult`.
- `Success.structuredValue` POJO serialized via `PayloadSerializer` → `JsonDocument`, then output schema validation; violation ⇒ `ToolResult.error(msg)` (tool-level error, not JSON-RPC), outcome `PayloadFailure` `OperationOutcome`.
- Exceptions: `InvalidArgumentException` ⇒ invalid params with message; bare `IllegalArgumentException` ⇒ "Invalid params" (message hidden); else internal error → [[errors]].
- Task path → [[tasks]].

## 📚 Resources specifics

- `resources/read`: invalid URI (blank, >8192, `URISyntaxException`) ⇒ invalid params; exact URI match first, then **most specific template** (longest literal after stripping `{…}`, tie → name) `DefaultResourceRegistry#isValidResourceUri`, [DefaultResourceRegistry#resolve](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/resources/DefaultResourceRegistry.java); not found ⇒ `RESOURCE_NOT_FOUND` with `{uri}` data.
- Registry entries carry private-cache isolation from metadata-sensitive annotated handlers into response mapping; ordinary handlers keep the public default ([DefaultResourceRegistry#privateCaching](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/resources/DefaultResourceRegistry.java), [ResourceMethodHandlers#readResult](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/resources/ResourceMethodHandlers.java)).
- Template parsing: RFC 6570-ish `UriTemplate` (`UriTemplate#create`) → `Map<String, UriTemplateValue>`.
- `resources/subscribe|unsubscribe` need session; `notifyResourceUpdated(uri)` → subscribed sessions + `subscriptions/listen` streams; `DefaultResourceRegistry#mayDeliver` checks current visibility and scopes against the original subscriber before each update. Dead session ids pruned lazily `DefaultResourceRegistry`.
- MIME guessing from bundled `mime-types.csv` (`ext,mime,isText`) `MimeTypes`.

## 🗣️ Prompts / completions specifics

- `prompts/get`: prompt `inputSchema` (derived from arguments) validated with input validator `PromptsGetHandler#handleAsync`; result `PromptResult.Messages | InputRequired`.
- `completion/complete`: no handler ⇒ empty result (not error); >100 values truncated + `hasMore=true` `CompletionCompleteHandler#MAX_VALUES`, `CompletionCompleteHandler#handleAsync`.
- A completion goes with the feature that guards it: removing a prompt, a static resource or a template removes every completion reference it guarded that no remaining feature guards (a template guards its literal URI template and each concrete URI it resolves). A completion for a reference no feature ever guarded stays (standalone, e.g. `ProgrammaticCompletions`). The completions go first, inside `CompletionRegistry#removeGuarded`, the lock completion registration also takes, so none lands between the two removals and survives unguarded. Resource and template writers share the resource write lock during publication and cleanup. [DefaultCompletionRegistry#authorized](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/completions/DefaultCompletionRegistry.java) reads the registration before and after the policy check without locking. Replacement yields no suggestions. A request past both reads may finish with the authorized handler. `DefaultPromptRegistry#unregister`, `DefaultResourceRegistry#unregisterByUri`, `DefaultResourceRegistry#unregisterTemplate`.
- Completion registration is last-write-wins per target (`DefaultCompletionRegistry#registerForPromptAsync`). Derived handlers (enum auto-completion) instead go through the `@InternalApi` `CompletionRegistry#registerForPromptIfAbsent` / `#registerForResourceIfAbsent`, so an explicit handler is never clobbered. Public `Completions` deliberately has no if-absent method — a registration context carrying a caller's own `Completions` cannot take a derived handler and fails fast — see [[declarative-configuration]].

## 📡 subscriptions/listen (2026-07-28)

`SubscriptionsListenHandler` + [SubscriptionRegistry](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionRegistry.java):
- Only when mapper `supportsSubscriptionsListen`. [SubscriptionRegistry#decode](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionRegistry.java) reads registered [SubscriptionTopic](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionTopic.java) keys; unknown keys are ignored. Built-in topics live with their feature handlers; the tasks extension registers `taskIds` ([McpTaskBinding#registerSubscriptionTopic](../../extensions/tachyon-extensions-tasks/src/main/java/dev/tachyonmcp/extensions/tasks/McpTaskBinding.java)).
- [SubscriptionFilter#authorize](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionFilter.java) narrows requested values before ack. [SubscriptionRegistry#publish](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionRegistry.java) fans out every topic through one path; [McpResponseMapper#subscriptionNotificationParams](../../tachyon-core/src/main/java/dev/tachyonmcp/core/protocol/mcp/v2026_07_28/codecs/McpResponseMapper.java) merges each stream's `_meta.io.modelcontextprotocol/subscriptionId` over existing metadata.
- Task route (session) delivery happens alongside subscription fan-out; see [[tasks]] and [DefaultTachyonServer#notifyTaskStatus](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/DefaultTachyonServer.java).
- `activate` under lock: register + ack `notifications/subscriptions/acknowledged` as **first** event (SEP-2575) `SubscriptionRegistry#activate`.
- Returned future and Observation both span the whole stream lifetime; completes on disconnect (`Cancelled`) or genuine transport failure (`StreamFailed(causeType, cause?)`), never early at establishment `SubscriptionsListenHandler#handleAsync`.
- Terminal continuation threading and ack timestamp publication: [[observability]].
- Disconnect ⇒ remove + cancel; shutdown `closeAll` ⇒ graceful `resultType: complete` result `SubscriptionRegistry#closeAll`. Closed until `SubscriptionRegistry#reopen` (transport `stop()`): a late `activate` sends the ack, then completes gracefully, never registers.
- Fan-out writes via `offerEvent` (never blocks): slow subscriber disconnected, others not held under the lock [SubscriptionRegistry#push](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/features/subscriptions/SubscriptionRegistry.java), [[sse-streams]].

## 🧩 Built-in handlers

`registerDefaults` `DefaultTachyonServer#registerDefaults`: `initialize`, `server/discover`, `ping`, `subscriptions/listen`, tools/resources/tasks/prompts/completion handlers, optional `logging/setLevel`. `DiscoverHandler` returns supported versions desc + capabilities + identity + advertised extensions `DiscoverHandler#handle`.

Related: [[tasks]], [[extensions]], [[json-layer]], [[request-lifecycle]].

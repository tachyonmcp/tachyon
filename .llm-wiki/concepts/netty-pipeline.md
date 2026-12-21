---
title: Netty pipeline
tags: [concept, transport, netty]
sources: [tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/, tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/http/]
updated: 2026-12-21
commit: cdaa9438
---

# 🧪 Netty pipeline

Verdict: one static-order pipeline per channel. Every registered `Protocol`'s handlers sit in it unconditionally and no-op for other versions — no dynamic surgery except the **init→operation** handler swap.

## 🔌 Server bootstrap

`NettyServer` `NettyServer`
- I/O engine `AUTO` ⇒ `NettyIoEngine.detect()` order **io_uring > epoll > kqueue > NIO**, reflective, cached per JVM `NettyIoEngine#IO_URING`, `NettyIoEngine#detect`.
- Event loops = **platform** threads `netty-io` (native transports pin anyway) `NettyServer#NettyServer`.
- `SO_BACKLOG 1024`, `TCP_NODELAY`, `SO_KEEPALIVE`, write watermark 32K/128K `NettyServer#NettyServer`.
- Failed bind (or interrupted wait) ⇒ constructor closes the channel if still open and shuts the group down before rethrowing: nothing else holds the group, `DefaultTachyonServer#close` can't reach it. Interrupt restored, original failure propagates `NettyServer#NettyServer`. Native transports throw `NativeIoException`, NIO `BindException`. Test: e2e `ServerRestartTest#failedStartOnOccupiedPortReleasesEventLoopsAndCanBeRetried`.
- `stopAccepting()` closes server channel only; `close()` closes children + event loops (graceful 0..3s) `NettyServer#stopAccepting`.

## 🧱 Handler order

`McpChannelInitializer.initChannel` `McpChannelInitializer`

| # | Name | Handler | Rejects / does |
|---|---|---|---|
| 1 | `flush` | `FlushConsolidationHandler` | batch flushes |
| – | `logger` | `LoggingHandler` | only if logger `dev.tachyonmcp.transport.netty.channel` is DEBUG or TRACE, decided once at class load `McpChannelInitializer#wireLogger`. TRACE: `ByteBufFormat.HEX_DUMP`, every byte, `Authorization` included ⇒ never on in production. DEBUG: `ByteBufFormat.SIMPLE`, events and sizes only. One shared `@Sharable` instance |
| 2 | `http` | `HttpServerCodec` | |
| – | `session-touch` | `SessionTouchHandler` | added lazily after `http` (ahead of `http-pipelining`) when session bound; every outbound write `touch()`es session `SessionTouchHandler#install` |
| 3 | `http-pipelining` | `HttpPipeliningGate` (per channel) | one request in flight per connection: a pipelined request (and its content) is queued until the previous response's `LastHttpContent` is written, so responses leave in request order (RFC 9112 §9.3.2) — errors, JSON, 202 and POST-SSE alike. `1xx` doesn't complete a request. A final non-keep-alive response drops the queue **and** every later request: nothing runs unanswered `HttpPipeliningGate#write`. Cap `NetworkConfig#maxPipelinedRequests` (default 16, `0` = no pipelining) queued requests: one more ⇒ it and every later read are released unrun, and once the ones ahead are answered it gets `429 Too Many Requests` + `Connection: close` (no CORS: it never passed the guards), then the channel closes `HttpPipeliningGate#channelRead`, `HttpPipeliningGate#drain`. Owns `autoRead` → 🌊 Backpressure: it also honours a hold other handlers ask for, `HttpPipeliningGate#holdReads` / `HttpPipeliningGate#releaseReads` (used by `authentication`), in every path that turns reads back on (`HttpPipeliningGate#updateAutoRead`) |
| 4 | `http-keep-alive` | `HttpServerKeepAliveHandler` | honors `Connection`; responses set keep-alive intent |
| – | `liveness` | [LivenessHandler](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/http/LivenessHandler.java) (shared) | only when `NetworkConfig#livenessPath` set (`McpChannelInitializer#livenessHandler`). Right after `http-keep-alive`, **ahead of `dns-rebinding`**: a k8s probe sends pod IP as `Host`, no token, and the answer holds no data. Behind pipelining + keep-alive ⇒ ordered, `Connection` honored. Path match via `EndpointValidatorHandler#normalizedPath` (query, trailing `/` ignored). `GET`/`HEAD` ⇒ `200`, `no-store`, `UP` `text/plain` or `{"status":"UP"}` when `Accept` contains `application/json` (substring, no q-values) from two pre-rendered unreleasable buffers (`duplicate()`); other methods ⇒ `405` + `Allow: GET, HEAD` + close via `ChannelHandlerUtils#markRejected`. Declared body (`Content-Length` ≠ 0, chunked, decode failure) ⇒ answered + close + `markRejected`, so `dns-rebinding` drops the chunks: it sits ahead of the aggregator's size limit `ChannelHandlerUtils#declaresBody`. Bodyless `GET`: trailing empty `LastHttpContent` flows on `LivenessHandler#channelRead` |
| 5 | `dns-rebinding` | `DnsRebindingProtectionHandler` | 403; 400 absolute-form `Host` mismatch; rewrites accepted absolute-form to origin-form, so `mcp-endpoint` and later see a path only → [[security-guards]] |
| 6 | `mcp-endpoint` | `EndpointValidatorHandler` | 404 path ≠ endpoint (trailing `/`, query ignored) `EndpointValidatorHandler#channelRead`. **Only** path check: every handler after `protected-resource-metadata` and `Protocol#matches` trust it, so a custom `endpointPath` works end to end. Ahead of CORS ⇒ other paths get no CORS grant. With bearer tokens it also lets `ProtectedResourceMetadata#paths` through (`EndpointValidatorHandler#alsoServed`), so the metadata gets the CORS policy |
| – | `cors-mcp-param` | `CorsPreflightHandler` | just before `cors`: canonicalizes the preflight Origin for Netty during the synchronous call, applies its original `CorsDecision` (including Vary on misses), then clears call-scoped state; appends requested `Mcp-Param-<token>` names to a granted preflight's `Access-Control-Allow-Headers` (no `*`) `CorsPreflightHandler#write` |
| 7 | `cors` | `TachyonCorsHandler` | always (non-null `NettyServerConfig#corsConfig`, default `NettyServerConfig#defaultCorsConfig`); answers preflights synchronously with Netty's method/header logic and `CorsPreflightHandler`'s request decision; `write()` is a pass-through — writers apply the request's own `CorsDecision` (`TachyonCorsHandler#decide`) → [[security-guards]] |
| – | `protected-resource-metadata` | `ProtectedResourceMetadataHandler` (shared) | only with bearer tokens (`SecurityConfig.Authentication.Bearer`), right after `cors` and ahead of `authentication`. Behind `dns-rebinding` (the Origin/`Host` check applies) and behind the one CORS policy: a browser's preflight to the metadata paths is answered by `cors` and never reaches it. `GET` and `HEAD` on the RFC 9728 paths (`ProtectedResourceMetadata#paths`: path-inserted and root) ⇒ `200 application/json` from the one pre-rendered direct unreleasable buffer (`duplicate()`, no copy and no refcount per answer; `HEAD`: the same headers, `Content-Length` included, no body), the request's CORS decision, keep-alive per request, no token; a request that declares a body (`ChannelHandlerUtils#declaresBody`, shared with `liveness`) is answered with `Connection: close` and marked rejected, so its body is dropped at `dns-rebinding` and never streams ahead of the size limit; any other method ⇒ `405` + `Allow: GET, HEAD` + `Connection: close`. It consumes every request for its paths. Everything else passes untouched: a `/.well-known/` prefix test comes first and allocates nothing, so an MCP request pays one string comparison. A bodyless `GET`'s trailing empty `LastHttpContent` is no `HttpRequest`, so it flows on untouched (`ProtectedResourceMetadataHandler#channelRead`); the declared-body close is `AbstractDiscoveryTest#aGetThatDeclaresABodyIsAnsweredAndTheConnectionCloses` → [[authentication]] |
| – | `authentication` | `AuthenticationHandler` (per channel) | only with a provider, **on the request head**, right after `cors` and ahead of everything that answers or reads. Provider (method, URI, headers; never a body) runs on `ServerEngine#executor`; meanwhile the later `HttpContent` is held and `channelReadComplete` swallowed. Reads are paused through the gate **lazily**: only if the body is still incomplete when a read ends, or once more than `AuthenticationHandler#HOLD_LIMIT` (64 KB) is held (a read loop can deliver several buffers before it completes). A request that arrives whole, with its `LastHttpContent`, pauses nothing, so no `autoRead` flips on the common path; what is held is bounded by the limit plus one buffer. Accepted ⇒ head and held content replayed in order, reads resume, one `channelReadComplete`; refused ⇒ held content released, `TachyonCorsHandler#decide` applied, `Connection: close`: 401/400/500, or 503 + `Retry-After` at `SecurityConfig#authenticationTimeout` (`ctx.executor().schedule`, cancelled on an answer; a late result is ignored by an attempt identity check) or at once when the server's `SecurityConfig#maxPendingAuthentications` permits are all held (`Semaphore` per server, one permit per provider call, returned in `AuthenticationHandler#authenticate` when the provider returns, so a timed out or abandoned request still holds it). Timeouts and capacity refusals log WARN once in 100. Released on reject, timeout, `channelInactive` and handler removal. Result is published with `ChannelHandlerUtils#recordCaller` and taken once by the handler that processes the request (`ChannelHandlerUtils#takeCaller`, which fails closed with a 500), which passes it down explicitly; its `SecurityContext#expiresAt` reaches `SseExpiry` as an argument when a stream starts → [[authentication]], [[sse-streams]] |
| 8 | `mcp-header-guard` | `McpHeaderGuardHandler` | 400 duplicate singleton MCP header (incl. SEP-2243 mirrors); body-independent, so it runs pre-aggregation `McpHeaderGuardHandler#hasDuplicateSingleton` |
| 9 | `protocol-version` | `ProtocolVersionHandler` | every POST: resolve protocol, bind ctx, or flag unsupported. Flag is a channel attr, cleared on **every** request: a flagged request refused before #14 (aggregator 413 keeps keep-alive open) must not reject the next one on the connection `ProtocolVersionHandler#channelRead` |
| 10 | `accept-header` | `AcceptValidationHandler#INSTANCE` | 406 |
| 11 | `content-type` | `ContentTypeValidationHandler#INSTANCE` | 415 JSON-RPC `-32600` on POST without `application/json`: a CORS "simple" request no preflight gated. Every POST past `mcp-endpoint`, no path match `ContentTypeValidationHandler#channelRead` |
| 12 | `stateless-mcp` | `StatelessValidatorHandler` | only stateless server: 404 on session/Last-Event-ID headers, 405 DELETE |
| 13 | `http-aggregator` | `CorsHttpObjectAggregator(maxContentLength)` | 413/417 with the request's CORS decision; Netty's close rule kept (`CorsHttpObjectAggregator#handleOversizedMessage`). `Expect` rejects close the connection (Netty ≥ 4.2.22 default, request-smuggling fix) and are decorated through `CorsHttpObjectAggregator#newContinueResponse` using an independent copy; successful 100 Continue is unchanged |
| 14 | `unsupported-protocol-version` | `UnsupportedProtocolVersionHandler` | 400 JSON-RPC error with body `id` + supported list `UnsupportedProtocolVersionHandler#channelRead` |
| 15 | `interaction` | `InteractionHandler` | fallback protocol resolve for GET/DELETE; lifecycle events → ctx `InteractionHandler#userEventTriggered` |
| 16 | `idle` | `IdleStateHandler` | if reader/writer idle > 0 |
| 17 | `mcp-header-match` | `McpHeaderMatchHandler` | SEP-2243 mirror **agreement** vs body, every version, ungated `McpHeaderMatchHandler#channelRead` |
| 18 | `mcp-<ver>-*` | `Protocol.requestHandlers(server)` for each protocol | 2025: none; 2026: `RequestValidationHandler` (`_meta`/removed methods) → `RequiredHeadersHandler` (mirror **presence**) → `ExtensionNegotiationHandler` |
| 19 | `mcp-phase-init` | `McpInitializationHandler` (per channel) | first request |
| 20 | `lifecycle` | `LifecyclePipelineCoordinator` | replaces `mcp-phase-init` (phase 19) → `mcp-phase-operations` |
| – | customizer | `ServerBuilder.pipelineCustomizer` | user hook, runs last `InteractionHandler` |

## 🔁 Phase swap

- `InteractionEvent` sealed: `OperationStarted(session?)`, `ShutdownStarted(sessionId?)`, `ShutdownComplete` `InteractionEvent`.
- `LifecyclePipelineCoordinator` on `OperationStarted` → `pipeline.replace(init, ops, new McpOperationHandler)` `LifecyclePipelineCoordinator#userEventTriggered`; on `ShutdownStarted` → `McpHandlerManager.onShutdownStarted` removes session on executor `McpHandlerManager#onShutdownStarted`.
- POST without session id stays under the init handler during dispatch: `initialize` fires `OperationStarted(localSession)` **before** writing its response; other requests dispatch without a phase swap [McpInitializationHandler#handleRequest](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpInitializationHandler.java), [McpInitializationHandler#dispatchPreSessionRequest](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpInitializationHandler.java). Session-header requests, GET and DELETE forward to operations; OPTIONS answers directly [McpInitializationHandler#forwardToOperationHandler](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpInitializationHandler.java). Both phases exempt heartbeat-enabled SSE from reader-idle closure only → [[sse-streams]].
- A pipelined request can't race the swap: `http-pipelining` holds it until `initialize`'s response is written, after `OperationStarted` fired.
- Init channel closed abruptly with a session ⇒ `ShutdownStarted` ⇒ session removed `InteractionEvent`.

## 🧷 Per-channel state

| Attr | Key | Proof |
|---|---|---|
| `ChannelContext` (protocol, session, lifecycle, enabled extensions, attrs; no caller: `securityContext()` throws, the request's `DispatchContext` holds it) | `InteractionHandler.INTERACTION_CONTEXT_KEY` | `InteractionHandler#logger` |
| `Session` | `tachyonSession` | `ChannelHandlerUtils#SESSION_KEY` |
| rejected flag (drop rest of request) | `tachyonRequestRejected` | `ChannelHandlerUtils` |
| unsupported version | `unsupportedProtocolVersion` | `ProtocolVersionHandler.java` (`UNSUPPORTED_VERSION_KEY`) |
| first abnormal close cause | `closeFailure` (`setIfAbsent`) | [ChannelHandlerUtils#markCloseFailure](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/ChannelHandlerUtils.java) |
| SSE heartbeat active/future | `sseHeartbeatActive` | `SseHeartbeat` |

Written by `PostSseStream#closeOnWriteFailure`, `SseHeartbeat#send` and `McpOperationHandler#exceptionCaught` — [[sse-streams]].

⚠️ Keep-alive socket may carry different protocol versions (proxy pooling). Stateless servers and 2026-07-28 get a fresh context per POST; stateful older protocols keep it only while the version matches. [ProtocolVersionHandler#channelRead](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/ProtocolVersionHandler.java).

## 🌊 Backpressure

`HttpPipeliningGate` is the single `autoRead` owner: `autoRead = writable && nothing queued` `HttpPipeliningGate#channelWritabilityChanged`. Reads stop on the first queued pipelined request, so the queue holds at most one read's worth; clients that don't pipeline keep `autoRead` (and disconnect detection) untouched `HttpPipeliningGate#channelRead`. ⚠️ While a request is queued a client FIN is noticed only when the in-flight response completes or fails. Stuck in-flight request ⇒ reader-idle closes the channel as before. `Session.send` drops (returns false) when connection not writable — event stays in log for replay `Session#send`.

Sustained non-writability on a heartbeat stream ends in writer idle, which both phases honor [SseHeartbeat#ignoresIdle](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseHeartbeat.java) → [[sse-streams]]. A resumable GET stream closes sooner: `McpOperationHandler#channelWritabilityChanged` forwards to `NettySseConnection#onWritabilityChanged`, whose stall timer closes after `sseStallTimeout` → [[sse-streams]].

## 📤 Response helpers

`ChannelHandlerUtils` `tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/ChannelHandlerUtils.java`: `sendPlainTextAndClose`, `sendResponseAndClose` (keep-alive false ⇒ `Connection: close`), `sendAcceptedAsync` (202), `completeOn(future, transportCompletion)`, `isRefused` (RejectedExecution ⇒ 503 "Server shutting down"), `captureInitRequest` (detached headers copy for custom `SessionIdGenerator`, only if `readsRequest()`) `SessionIdGenerator`.

`rejectWithServerError(ctx, req, id, error)` `ChannelHandlerUtils#rejectWithServerError` is the shared JSON-RPC rejection for post-aggregation validators: maps a `ServerError` through the **negotiated** protocol's `responseMapper`, so the same call answers 400/-32020 on 2026-07-28 and 200/-32001 on 2025-11-25. Releases `req`.

Related: [[request-lifecycle]], [[security-guards]], [[sse-streams]].

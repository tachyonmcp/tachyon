---
title: SSE streams
tags: [concept, transport, sse]
sources: [tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpInitializationHandler.java, tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/, tachyon-core/src/main/java/dev/tachyonmcp/core/server/OutboundSseStream.java, tachyon-core/src/main/java/dev/tachyonmcp/core/server/OutboundSseStreamMessageRouter.java, tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpOperationHandler.java]
updated: 2026-12-21
commit: cdaa9438
---

# 📡 SSE streams

Verdict: two stream kinds. **POST-SSE** = per-request, lazy: JSON response unless handler emits server→client message first, then upgrades to `text/event-stream` and final response is last event. **GET-SSE** = session listening stream (stateful) or empty stream (stateless). Every event id is globally unique counter, suffixed `#<streamKey>` for POST streams → replay never crosses streams.

## 🧱 Abstractions

| Type | Role | Proof |
|---|---|---|
| `OutboundSseStream` | transport-neutral: `start`, `started`, `writeEvent` (may block off I/O thread), `offerEvent` (never blocks), `comment`, `close`, `onClose`, `streamKey`, `channelId` | `OutboundSseStream` |
| `onClose` | callbacks queued on the stream, run once by its single `closeFuture` listener; a stream ended as plain JSON drops the listener and its callbacks ⇒ keep-alive connections gather no per-request listeners; registered after the close ⇒ runs at once | `PostSseStream#onClose` |
| `PostSseStream` | Netty impl, state machine `NEW/OPEN/CLOSED_UNOPENED/CLOSED_OPENED`, lifecycle on event loop, producer-side encode + byte budget | `PostSseStream` |
| `NettySseConnection` | `SseConnection` for GET stream, close listener | `NettySseConnection` |
| `SseManager` | open GET streams, priming, replay | `SseManager` |
| `SseHeartbeat` | `:\r\n` comment every interval on EL; skip when unwritable; failed tick stashes the cause then closes | `SseHeartbeat#enable`, `SseHeartbeat#send` |
| `SseSerializer` | `id:/event:/data:` framing into pooled buf, split on newlines | `SseSerializer` |
| `OutboundSseStreamMessageRouter` | ThreadLocal `(sessionId, stream)` during dispatch → divert session notifications onto POST stream | `OutboundSseStreamMessageRouter#logger` |

## 📮 POST-SSE flow

1. `PostSseStream` created per POST; `streamKey` = one counter draw (not JSON-RPC id — clients reuse ids) `PostSseStream#PostSseStream`. That same draw is the priming event's id, so it precedes every id drawn later during dispatch — senders draw ids while the POST is still buffered (`DefaultTachyonServer#sendSerializedNotification`), so a freshly drawn priming id would outrank them and a resume from it would skip the notification.
2. Handler emits notification/progress/log/request → `start()` → writes 200 + SSE headers (`Connection: close`, `X-Accel-Buffering: no`) + enables heartbeat + priming event `id=<n>#<key>` with empty data (SEP-1699) unless events queued `PostSseStream#doStart`, `HttpHelpers#setSseStreamHeaders`. `start()` returns a `CompletionStage<Void>` that completes once that initial write (queued events included) is flushed — used by `subscriptions/listen` to time its ack, not just scheduling it `OutboundSseStream#start`, `SubscriptionsListenHandler#handleAsync` → [[observability]]. A second `start()` mirrors the outcome of the call that opened the stream (`comment()` self-start included) instead of reporting success early; `start()` on a closed stream fails `ClosedChannelException` `PostSseStream#doStart`.
3. `ctx.notifications().comment(msg)` self-starts stream → token-free keep-alive `PostSseStream#comment`, `NotificationsImpl#comment`.
4. Handler done, stream started ⇒ final response finalized on VT: append `ResponseEvent` to log (stateful), write, `terminateAsync()` (last chunk + close) `McpOperationHandler#finalizePostSseResponse`.
5. Stream never started ⇒ `terminate()` (neutralize so late message can't open a second response on pooled socket) then plain JSON `McpOperationHandler#completePostRequest`.
6. Final write dropped (client gone) ⇒ `redeliverOnReconnect`: if session's current GET connection resumed **this** stream key, send live; else wait for replay `McpOperationHandler#redeliverOnReconnect`.

## 🧯 Slow readers

Producer measures the event once ([SseSerializer#measure](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseSerializer.java): one allocation-free `long` = exact size + UTF-8 size of a single-line data field; multi-line data recounts per line), [PostSseStream#reserve](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/PostSseStream.java) admits it (+128 B task overhead), only then encodes into a buffer of exactly that size, reusing the measured data size as the UTF-8 reserve (Netty's `writeUtf8` reserves 3× per char and would grow it; short `id`/`event` are recounted; a reserve is never derived from the total, since Netty's fast path writes it without bounds checks) — a parked producer holds no buffer; a rejected write never allocates. The final response never waits, so it is encoded first and reserves `readableBytes`. Plain `SseSerializer#encode` (GET-SSE, priming) keeps Netty's single-pass `writeUtf8`. Event loop only queues or `writeAndFlush`es the ready buffer. Budget = `NetworkConfig#maxPendingSseBytes`, default 64 KiB (≈ 190–240 progress notifications of 150–220 B wire + 128 B overhead; ≈ 140 log messages with 200-char data; 7 × 8 KiB events); `0` = no buffering. One oversized event permitted beyond it, so `0` ⇒ exactly one write in flight (stop-and-wait). Non-parking limit (`OFFER`, and `WAIT` on an I/O thread) falls back to the channel write high watermark when the budget is `0` (`PostSseStream#maxOfferedBytes`): two back-to-back loop writes must not close a healthy client. [PostSseStream#dispatch](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/PostSseStream.java) releases capacity on write-promise completion — covers pre-start queue, loop tasks, outbound buffer.

Budget full — admission mode `PostSseStream.Admission`:
- `WAIT` (`writeEvent`/`comment`) off Netty I/O threads ⇒ producer parks ([PostSseStream#awaitCapacity](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/PostSseStream.java)) until a write completes or the channel closes. Fast tool slows to the client's pace. Stalled client ⇒ writer idle timeout closes channel ⇒ producer wakes, later writes drop. Loop signals the `Condition` only when `capacityWaiters > 0`. Interrupted park (e.g. `cancel(true)`) ⇒ sentinel `-1` stops admission, graceful `close()` (`retry:` + last chunk): no silent gap, later events never land past the dropped one.
- `WAIT` on any Netty I/O thread (this channel's loop, or a `FastThreadLocalThread` of another client, e.g. an async tool continuing on a WebClient callback — `PostSseStream#onIoThread`), or `OFFER` (`offerEvent`) ⇒ never parks, limit = `maxOfferedBytes`; past it, sentinel `-1` stops admission, wakes parked producers, one abnormal close (`SSE pending write limit exceeded`) queued as a loop task — never run inside the caller's write.
- `FINAL` (`writeEvent(long, byte[], Runnable)`) ⇒ always admitted, never parks: last write, bounded by one event. No-session POSTs write it on the event loop (`McpInitializationHandler#completeDispatch`); a slow reader must not lose the result to the limit. `SubscriptionRegistry#push` uses `offerEvent`: fan-out under the registry lock must never wait on one slow subscriber.

Failed final writes invoke the re-delivery callback (caller thread on admission failure, loop on write failure).

[PostSseStream#start](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/PostSseStream.java) shares one future and submits at most one start task: repeated notifications cannot bypass the byte budget with start tasks. Close discards pre-start events; terminating an unopened stream removes its close listener so plain HTTP keep-alive requests do not accumulate listeners.

Tests: `PostSseSlowReaderTest` — non-reading TCP client parks the producer (also with the event loop held at a barrier: loop tasks stay < 160) until writer idle closes it, another client still pings; a reading client receives a 4096 × 8 KiB burst in full, no close; a slow reader behind a full budget still gets a 256 KiB result; an interrupted producer ends the stream with a gap-free prefix + `retry:`; a producer on a foreign Netty loop never parks, the slow client is closed at once and that loop stays responsive. `PostSseStreamTest` pins fail-fast accounting on the loop (deferred close), configured budget + no allocation for a rejected write, high-watermark fallback at budget `0` for loop writes and `offerEvent`, final response past a full budget, budget recovery, one large final response, pre-start cleanup, and buffer release.

Initial headers and every queued event are aggregated with Netty `PromiseCombiner`; a successful final write cannot hide an earlier failure [PostSseStream#doStart](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/PostSseStream.java). The close attribute preserves the first failure with `setIfAbsent` [ChannelHandlerUtils#markCloseFailure](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/ChannelHandlerUtils.java).

## 👂 GET-SSE flow

- Stateless server: `openStatelessStream` — headers, `retry: 3000`, heartbeat, priming, nothing else `SseManager#openStatelessStream`.
- Stateful: requires `MCP-Session-Id` (400) and a local or hydrated session owned by the caller (404, same as an unknown id; a `Last-Event-ID` resume by another caller replays nothing) `McpOperationHandler#handleGet`, `McpOperationHandler#ownedBy`.
- `openStream`: new `NettySseConnection` replaces session connection (previous one **closed**); close listener detaches only if still current `SseManager#openStream`, `Session#connection`.
- `Last-Event-ID` parsed once into `ResumeCursor` (`<n>[#<key>]`, both numeric; malformed ⇒ fresh stream) `SseManager.ResumeCursor#parse`. Valid ⇒ remember `resumingStreamKey`, priming event **echoes the cursor** (not a fresh id), replay on executor. A fresh id would outrank the backlog and drop `#key`: drop after priming, resume from it ⇒ backlog skipped `SseManager#openStream`.
- 2026-07-28 has no GET (protocol `matches` POST only); uses `subscriptions/listen` POST stream instead → [[feature-registries]].

## ⏪ Replay

`SseManager#missedEvents`: take all session events, keep `sseId > n` **and** `streamKey == key` (null = GET stream), convert via `ServerEngine.toSseEvent` (request/cancel events skipped) `ServerEngine#wireEventId`. Replay failure ⇒ close, client resumes again `SseManager#replay`.

Replay gate `NettySseConnection#replay`: a resuming connection starts in replay mode; live `send` is held (event loop) until the backlog is queued ahead of it, minus held ids ≤ last replayed (dedupe of the snapshot overlap). Live can't overtake backlog ⇒ `Last-Event-ID` never jumps a gap. Priming bypasses the gate `NettySseConnection#prime`.

Slow client (GET): never drop on an open stream. One `pending` queue (event loop); `flush` writes while `isWritable`, then holds. Nothing held + writable ⇒ `send` writes directly, no measure/queue (`NettySseConnectionBenchmark`). `McpOperationHandler#channelWritabilityChanged` → `NettySseConnection#onWritabilityChanged`: writable ⇒ cancel stall timer + flush; unwritable ⇒ arm timer. Timer fires still unwritable after `NetworkConfig#sseStallTimeout` (30s, `0` = off) ⇒ **hard** close (stalled peer can't drain a graceful one; client's `Last-Event-ID` = last complete event) `NettySseConnection#abort`. Held live bytes > `maxPendingSseBytes` (high watermark if `0`; one oversized **live** event allowed, replayed ones don't count) ⇒ same close `NettySseConnection#abortIfOverBudget`. Checked only outside replay mode: after `send` flush and once `replay` has flushed the backlog. Replayed events count 0 bytes and live events held during a slow backlog read are not budgeted until it lands ⇒ no close→reconnect→replay loop; a post-replay close still advances `Last-Event-ID` past the flushed backlog. Burst rides through; stall resumes via `Last-Event-ID`.

## 🫀 Keep-alive math

`readerIdleTimeout` defaults to 60s; heartbeats default to 15s [NetworkConfig#DEFAULT_READER_IDLE_TIMEOUT](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/config/NetworkConfig.java). Heartbeats are outbound and never reset reader idle. Both [McpInitializationHandler#userEventTriggered](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpInitializationHandler.java) and [McpOperationHandler#userEventTriggered](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/McpOperationHandler.java) ignore reader-idle events while heartbeats run [SseHeartbeat#ignoresIdle](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseHeartbeat.java). Writer idle still closes: heartbeats write every interval, so writer idle means writes stalled. This covers sessionless POSTs, pending `initialize`, and in-session requests. Zero heartbeat interval leaves idle closure enabled [SseHeartbeat#enable](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseHeartbeat.java). Keep heartbeats below proxy idle timeouts, session TTL and `writerIdleTimeout`; no ordering against reader idle is required.

Stalled peer: the channel stays non-writable, [SseHeartbeat#send](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseHeartbeat.java) skips, no write completes, and `IdleStateHandler` fires writer idle after `writerIdleTimeout`. Both phases close then. Zero `writerIdleTimeout` disables it.

## ⏳ Token expiry

A stream must not outlive the token that opened it. [SseExpiry#arm](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseExpiry.java) is called where a stream starts, next to `SseHeartbeat#enable`, from the only two places that turn a channel into an SSE channel: `SseManager#writeOpeningFrames` (the 2025 GET stream, stateful and stateless) and `PostSseStream#doStart` (a streamed POST response and the 2026 `subscriptions/listen` stream, which is a `PostSseStream`). The stateless GET takes an expiry instant. Stateful GET and POST streams keep their opening request’s caller and derive expiry from it.

- [DefaultTachyonServer#sendSerializedNotification](../../tachyon-core/src/main/java/dev/tachyonmcp/core/server/DefaultTachyonServer.java) checks resource updates against the destination stream’s caller and sends on that same stream. [SseManager#missedEvents](../../tachyon-core/src/main/java/dev/tachyonmcp/core/transport/netty/sse/SseManager.java) applies the reconnecting caller’s permissions before replay.

- One timer per stream: `eventLoop().schedule` for `expiresAt - clock.instant()` (never negative, never early). `SseExpiry#arm` returns the timer; `PostSseStream#doClose` cancels it (`SseExpiry#cancel`), so a keep-alive connection serving many streamed responses keeps no timer for a stream that is over, and the GET stream cancels it from the channel's `closeFuture` (`SseManager#writeOpeningFrames`). Nothing per event, no allocation on the write path. `expiresAt == null` (anonymous, an API key) or a gap too large for a timer to count: no timer.
- The timer calls the stream's own graceful close: `retry:` hint, `LastHttpContent`, connection close (`NettySseConnection#close`, `PostSseStream#close`). The same close a server-initiated disconnect uses, so a 2025 client resumes from `Last-Event-ID` and loses no event, and a 2026 client listens again.
- A `subscriptions/listen` stream ends better than that: its handler registers `OutboundSseStream#onExpiry`, so `PostSseStream#expire` completes the listen request with the graceful `resultType: "complete"` result (Subscriptions § Graceful Closure, as `SubscriptionRegistry#closeAll` does on shutdown) and the stream ends with that response (`SubscriptionsListenHandler#handleAsync`).
- The timer runs on monotonic time; the expiry is judged by the server's clock. A timer that fires while that clock is still short re-arms for the rest, so a stream never ends before `expiresAt` (`SseExpiry#arm`).
- `PostSseStream` takes the server `Clock` for this, from `RuntimeConfig#clock`, the clock that judged the token.
- An in-flight tool call is not cancelled: closing a stream is a disconnect, and a disconnect never cancels (`DisconnectIsNotCancellationTest`). Stateful: its result is logged and replayable. Stateless: `responseUndeliverable()` completes when the connection closes.
- `subscriptions/listen`: the close runs `SubscriptionsListenHandler`'s `onClose` settle, which removes the registry entry and cancels the pending result, the same path as a client disconnect.
- L4 in `../../specs/features/auth` is a Tachyon decision; MCP is silent.

## 🧯 Close semantics

- `close()` writes `retry: 3000` then last chunk + close (client should reconnect) vs `terminate()` no retry `PostSseStream#doClose`, `NettySseConnection#doClose`.
- `terminateAsync` also completes on channel close so shutdown drain never hangs — but consults the recorded close cause first, because a failed terminating write closes the channel from its own listener and that fallback would otherwise report success for it `PostSseStream#terminateAsync`.
- `doClose` cancels heartbeats before the terminating chunk: the scheduled tick is otherwise cancelled only on channel close and could emit a comment the HTTP encoder no longer accepts `SseHeartbeat#cancel`, `NettySseConnection#doClose`.
- Fire-and-forget calls (`writeEvent`, `comment`, `close`, `terminate`) swallow a shutting-down loop's rejection; `start` fails its stage and `writeEvent(long, byte[], Runnable)` runs `onDropped` instead `PostSseStream#dispatch`, `PostSseStream#runOnEventLoopQuietly`.
- Every write (headers, priming/queued, events, comments, retry, last chunk) shares one failure listener: stash cause via `ChannelHandlerUtils#markCloseFailure`, then close — so `onClose` reports a transport failure, not an ordinary disconnect `PostSseStream#closeOnWriteFailure`. A heartbeat is written by the scheduler, not that listener, and does the same for itself — it is how an idle stream finds a dead peer `SseHeartbeat#send`.
- SSE responses always `Connection: close` — server hard-closes on end; advertising keep-alive raced FIN vs next request `HttpHelpers#HttpHelpers`.

Related: [[sessions]], [[request-lifecycle]], [[concurrency]].

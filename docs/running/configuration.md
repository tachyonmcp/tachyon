---
title: "Configuration"
weight: 30
sidebar_order: 30
toc: true
aliases:
  - /docs/configuraiton/
description: |-
  Configure Tachyon servers: network settings, native I/O engines, sessions, CORS, keep-alive, graceful shutdown, and more.
---

All configuration flows through `TachyonServer.builder()` (Java) or the `TachyonServer { }` DSL (Kotlin).

Java:
<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/BasicServer.java#config_basic_server -->
```java
var server = TachyonServer.builder()
    .info(i -> i.name("my-server").version("1.0"))
    .network(n -> n.port(8080).ioEngine(NettyIoEngine.AUTO))
    .session(s -> s.sessionTtl(Duration.ofMinutes(5)))
    .build();
server.start();
```

Kotlin:
<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinBasicMain.kt#config_kotlin_basic -->
```kotlin
val server = TachyonServer {
    info { name = "my-server"; version = "1.0" }
    network { port = 8080 }
    session { sessionTtl = 5.minutes }
}
```

## Network

Configured via `network { }` / `NetworkConfig.Builder`.

| Option | Default | Description |
|---|---|---|
| `host` | `127.0.0.1` | Bind address |
| `port` | — | Listen port; `0` picks a free port. Must be set before `start()` |
| `address` | — | Full `SocketAddress`; mutually exclusive with `host`/`port` |
| `endpointPath` | `/mcp` | HTTP endpoint path. Must start with `/`, no query, fragment or whitespace. Requests: a trailing `/` and the query string are ignored; any other path gets `404` |
| `readerIdleTimeout` | `60s` | Close connections with no inbound traffic for this long |
| `writerIdleTimeout` | `5m` | Close connections with no outbound traffic for this long |
| `heartbeatInterval` | `15s` | SSE heartbeat interval for silent listening streams; `<= 0` disables |
| `maxContentLength` | `1 MB` | Max aggregated HTTP request body |
| `maxPipelinedRequests` | `16` | HTTP/1.1 pipelined requests that may wait behind the one in flight on a connection. Responses always follow request order; the next request gets `429 Too Many Requests` once the ones ahead are answered, and the connection closes. `0` disables pipelining |
| `maxPendingSseBytes` | `64 * 1024` | Encoded, unsent output one POST-SSE stream may buffer before tools wait for the client; `0` disables buffering, see below. Also bounds live events held for a slow GET listening stream |
| `sseStallTimeout` | `30s` | How long a GET listening stream may stay unwritable (client not reading) before it closes and the client resumes with `Last-Event-ID`; `Duration.ZERO` disables, leaving stalls to `writerIdleTimeout` |
| `liveness()` / `liveness(path)` | off | Liveness probe on `/livez` or `path`, see [below](#liveness-probe) |
| `ioEngine` | `AUTO` | Netty I/O transport, see below |

`.port(int)` is also available as a top-level `ServerBuilder` shortcut.

For `host`, `port` and hostname settings when the server runs on a platform, see
[deployment](deployment.md).

### Keep-alive for long-running tools

```mermaid
sequenceDiagram
  participant McpClient
  participant TachyonServer
  participant LongRunningHandler

  McpClient->>TachyonServer: POST /mcp
  TachyonServer->>LongRunningHandler: invoke slow-progress tool
  LongRunningHandler->>TachyonServer: ctx.notifications().progress(...)/.comment()
  TachyonServer-->>McpClient: text/event-stream response
  TachyonServer-->>McpClient: SSE heartbeat comments
  LongRunningHandler->>TachyonServer: ToolResult.text("done")
  TachyonServer->>McpClient: tool-call result: "done"
```

`readerIdleTimeout` closes connections that receive **no inbound bytes** for its duration,
unless an SSE stream has heartbeats enabled. After a client finishes sending a request it stays
silent while waiting for the reply, so this timer also runs while your handler is computing.
A tool that takes longer than `readerIdleTimeout` (default `60s`) must upgrade to SSE with
heartbeats before the timeout expires to keep its connection open.

> **Note:** Set `readerIdleTimeout` to `Duration.ZERO` to disable the inbound idle timeout.

Keep the stream alive with **SSE + heartbeats**. Any server→client message on the POST upgrades
the response from buffered JSON to `text/event-stream`.
With a positive `heartbeatInterval`, both initialization and operation handlers ignore
**reader**-idle events on the upgraded stream. This applies to sessionless `2026-07-28` requests and legacy
requests, including `initialize`. A fixed-rate scheduler emits a `:\r\n` comment every
`heartbeatInterval` (default `15s`). Heartbeats are outbound writes: they do not reset the
reader-idle timer. There are two ways to trigger the upgrade:

- **`progress(token, ...)`** — when the client requested progress (sent `_meta.progressToken`).
  Forward that token, exposed as `ToolRequest.progressToken()`. A `null` token is **silently
  dropped** per the MCP spec (the client didn't opt in) — no bytes are sent, so it does **not**
  upgrade the connection or keep it alive.
- **`comment(msg)`** — a token-free SSE comment (`: msg`). Use it to keep alive when no progress
  token is available, since a dropped `progress(null, ...)` sends nothing. `comment()` emits a
  bare `:` heartbeat.

The progress token is available only from `ToolRequest`, so override `handle(ctx, ToolRequest)` or
`handleAsync(ctx, ToolRequest)` when forwarding progress. `comment(...)` needs no token and is
available from any handler's `InteractionContext`:

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/SlowTool.java#config_slow_tool -->
```java
class SlowTool extends AbstractToolHandler {
    SlowTool() {
        super(ToolDescriptor.builder().name("slow-task").description("Long task, kept alive").build());
    }

    @Override
    public ToolResult handle(InteractionContext ctx, ToolRequest request) throws Exception {
        var token = request.progressToken();          // client _meta.progressToken; null if absent
        for (int i = 0; i < total; i++) {
            // First call upgrades POST → SSE and arms the heartbeat.
            if (token != null) {
                ctx.notifications().progress(token, i, total, "step " + i);
            } else {
                ctx.notifications().comment("step " + i);   // token-free keep-alive
            }
            doSlowStep(i);
        }
        return ToolResult.text("done");
    }
}
```

Guidance:

- No token available? Use `comment(...)` — it upgrades and keeps the stream alive without one.
  A `null`-token `progress(...)` call is silently dropped (no throw, no bytes sent, no upgrade).
- Keep `heartbeatInterval` below proxy/load-balancer idle timeouts and, for stateful streams,
  below the session TTL. The heartbeat interval does not need to beat `readerIdleTimeout`:
  reader idle is a no-op while heartbeats run.
- Keep `heartbeatInterval < writerIdleTimeout` (default `15s < 5m`). Writer idle still closes
  heartbeat streams, so it catches a stalled peer.
- Size `readerIdleTimeout` for **dead-peer detection** (how long a silent connection may live),
  not for how long a tool runs. Bumping it to cover a slow tool is the wrong lever — use the SSE
  keep-alive pattern above.
- `heartbeatInterval <= 0` disables heartbeats; silent SSE streams then close on idle. Lower it
  below any proxy/load-balancer idle timeout sitting in front of the server.

A peer that stops reading leaves the channel non-writable. Heartbeats skip non-writable channels,
so no write completes and the stream closes after `writerIdleTimeout`, with or without a session.
Set `writerIdleTimeout` to `Duration.ZERO` to disable that close.

POST-SSE streams also limit pending output. Each stream buffers at most `maxPendingSseBytes` of
encoded, unsent output. The default, 64 KiB, lets a tool run ahead of its client by roughly 200
progress notifications (150–220 bytes on the wire each, plus 128 bytes of accounting overhead),
about 140 log messages with a 200-character payload, or 7 events of 8 KiB. Past it, a tool
sending progress, log messages or comments waits until the client catches up, so a fast tool runs
at the client's pace. Raise the limit (for example to `1024 * 1024`) to run further ahead, at the cost of up to that much memory
per slow client. Set it to `0` to disable buffering: the tool then waits until each event has
reached the socket. A waiting tool has not encoded its next event yet, so it holds no extra
buffer. The final tool result is always accepted, and one event larger than the limit may still
be sent, so large results are delivered.

A client that stops reading is closed after `writerIdleTimeout`, which also releases the waiting
tool. With `writerIdleTimeout` set to `Duration.ZERO`, the tool waits until the client
disconnects. If the waiting tool thread is interrupted (for example, the request is cancelled),
the stream ends with a reconnect hint instead of skipping the event. Each waiting tool holds its
thread: with a platform `threadFactory`, that is one OS thread per slow client.
`subscriptions/listen` never waits: a subscriber that falls a full budget behind is disconnected,
so it cannot delay notifications to other subscribers. With the limit at `0`, that budget is the
channel's write high watermark (64 KiB unless changed), so a burst of notifications to a healthy
subscriber still goes through. A tool writing from a Netty I/O thread, such as an async tool
continuing on a Netty-based HTTP client's callback, never waits either: it gets the same limit,
and the slow client is disconnected rather than stalling that client's connections. Stateful
clients can reconnect for retained events as described below; stateless clients must open a new stream.

### Reconnecting to an SSE stream

If the connection drops mid-call, a client with sessions enabled reconnects with
`Last-Event-ID` and Tachyon replays the events it missed. Two guarantees matter when you write
a tool:

- **Replay is per stream.** A resumed stream receives only the events of the stream it is
  resuming, never another stream's — the MCP resumability rule.
- **The final response survives the drop.** A tool's result reaches a client that reconnects
  after the stream closed, including when your handler closes its own stream before producing
  a result.

Neither needs configuration beyond enabling sessions, which
[Session](#session) covers. Replay reads from the session event store, so a custom
`SessionEventStore` participates in it.

A slow client on a GET listening stream never loses events on an open stream. While the channel
is unwritable, Tachyon holds new events and writes them once the client catches up, so a short
burst rides through. The stream closes instead when it stays unwritable longer than
`sseStallTimeout` (default `30s`), or when the held events exceed `maxPendingSseBytes` (the write
high watermark when that is `0`). The client then reconnects with the id of the last event it
received and gets the rest replayed. Resuming also survives a second drop: the first event on a
resumed stream carries the client's own `Last-Event-ID`, so a client that drops again before the
replay arrives resumes from the same point.

Resuming needs the reconnect to reach the instance that holds the session's event log. With more
than one instance, see [deployment](deployment.md#more-than-one-instance).

### CORS

The [DNS-rebinding guard](#dns-rebinding-protection) runs first and admits loopback origins,
on any port, plus any listed in `allowedOrigins`. CORS then answers the browser, so a page
served from a dev server such as `http://localhost:5173` can call a local server. Only the
MCP endpoint answers: a preflight to any other path gets `404` and no CORS grant. The one exception
is the OAuth [Protected Resource Metadata](authentication.md#discovery) of a bearer-token server, whose
preflight and `GET` are answered by this same CORS policy.

| Option | Default | Description |
|---|---|---|
| `allowedOrigins` | — (any loopback origin, answered `*`) | Origins the guard admits and CORS grants, answered with the origin and `Vary: Origin`. Once set, loopback origins not in the list are still admitted but get no CORS grant |
| `allowPrivateNetworks` | `false` | Answer private-network CORS preflights |
| `allowedHeaders` | — | Request headers granted beyond the built-in ones |

Each `allowedOrigins` entry is a serialized origin, exactly as a browser sends it in `Origin`:
`http(s)://host[:port]`. A path (even a trailing `/`), query, fragment, user info, `*` or `null`
is rejected when the server is built. Entries are stored canonical: scheme and host lower-cased,
default port dropped, so `https://App.Example.com:443` matches `https://app.example.com`. A
different port or scheme is a different origin. IPv6 literals use compressed lowercase notation,
so `http://[2001:0db8:0:0:0:0:0:1]` matches `http://[2001:db8::1]`. IPv6 zone IDs are rejected.

The guard applies the same rule to the request's `Origin`: anything that is not a serialized
`http`/`https` origin gets `403`. `Origin: null` always gets `403`, because any web page can send
it from a sandboxed iframe. An empty `Origin` is also rejected; an absent `Origin` remains valid
for non-browser clients.

Preflights and application responses use the same origin matching rules. With a finite
allowlist, admitted requests carrying an Origin receive `Vary: Origin` even when CORS does
not grant that origin. Body-limit and expectation errors (`413`/`417`) retain the request's
CORS decision, including when the connection is reused. A rejected request that carried an
`Expect` header closes the connection, so its body is never read as the next request.

Built in, with no configuration:

- Preflights grant `GET`, `POST` and `DELETE`.
- Preflights grant `Content-Type`, `Authorization`, `MCP-Protocol-Version`, `MCP-Session-Id`,
  `Last-Event-ID`, `Mcp-Method` and `Mcp-Name`, plus each per-tool `Mcp-Param-*` header the
  preflight asks for, by name. There is no wildcard: any other header needs `allowedHeaders`.
- Responses expose `WWW-Authenticate`, `MCP-Session-Id` and `MCP-Protocol-Version` to script.
- Browsers may cache a preflight for up to a day.
- Credentials are never allowed.

A POST must send `Content-Type: application/json`, or the server answers `415 Unsupported
Media Type` with a JSON-RPC `-32600` error and `"id": null`, since the body is never read. Browsers send `text/plain`, form and multipart bodies without a preflight, so
this rule keeps every browser request behind CORS.

### DNS-rebinding protection

Every request's `Host` (and, when present, `Origin`) header must resolve to
`localhost`/`127.0.0.1`, or the connection is rejected with `403 Forbidden`. `allowedHosts`
extends the `Host` check with additional authorities — e.g. a container reaching the server
via `host.docker.internal`. It does **not** widen the `Origin` check: a browser page on a
non-local origin is rejected unless that origin is in [`allowedOrigins`](#cors).

An absolute-form request line (`POST http://localhost:8080/mcp HTTP/1.1`) is accepted. Its
authority is what the server targets, so it passes the same check as `Host`, and a `Host` that
differs from it is rejected with `400 Bad Request`.

| Option | Default | Description |
|---|---|---|
| `allowedHosts` | — (localhost-only) | Extra `Host` authorities (`host` or `host:port`) accepted beyond localhost |

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/NetworkOptions.java#config_allowed_hosts -->
```java
.network(n -> n.allowedHosts("host.docker.internal:8096"))
```

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinConfiguration.kt#config_kotlin_allowed_hosts -->
```kotlin
network { allowedHosts += "host.docker.internal:8096" }
```

Entries are bare authorities, not URLs, matched case-insensitively; an entry without a port
matches that host on any port. See `DnsRebindingProtectionHandler`'s class docs for exact
matching rules (bracketed IPv6, multiple/missing `Host` headers, HTTP/1.0 exemption).

A server behind a public hostname must add that hostname here or every request through it is
rejected. See [deployment](deployment.md#3-public-hostname).

### Liveness probe

Off by default. `liveness()` serves `/livez`; `liveness(path)` serves `path`, which follows the
`endpointPath` rules and must differ from it.

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/LivenessOptions.java#config_liveness -->
```java
.network(n -> n.liveness()) // or n.liveness("/health/live")
```

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinLiveness.kt#config_kotlin_liveness -->
```kotlin
network { liveness() } // or liveness("/health/live")
```

`GET` and `HEAD` get `200` with `Cache-Control: no-store`. The body is `UP` as `text/plain`, or
`{"status":"UP"}` when `Accept` names `application/json`. Other methods get `405`. A probe that
sends a body is answered and the connection closes.

```shell
curl -i http://localhost:8080/livez
curl -i -H 'Accept: application/json' http://localhost:8080/livez
```

The probe is answered ahead of the DNS-rebinding guard, CORS and authentication. A Kubernetes
probe sends the pod IP as `Host` and carries no token; the answer holds no data to protect. It
proves the I/O loop answers, not that tools work.

```yaml
livenessProbe:
  httpGet:
    path: /livez
    port: 8080
```

### `Mcp-Param-*` character restrictions

On a `2026-07-28` request, a literal (non-Base64) `Mcp-Param-*` value may contain only
horizontal tab, space, and visible ASCII (`0x21`–`0x7E`); anything else is rejected with `400`
and JSON-RPC `-32020` (HeaderMismatch). Per SEP-2243 clients must Base64-wrap such values as
`=?base64?{value}?=` instead. Every `Mcp-Param-*` header on the request is checked, whether or
not it maps to an `x-mcp-header` tool argument.

Netty's decoder already rejects NUL/CR/LF, but decodes `0x80`–`0xFF` as ISO-8859-1 and passes
it through — that non-ASCII case is what this check catches.

### MCP header guard

Two request shapes let the HTTP view of a request and the executed view disagree. Both are
rejected with `400 Bad Request` before the body is read, and the connection is closed. Not
configurable.

**Duplicate singleton headers.** `MCP-Protocol-Version`, `MCP-Session-Id`, `Mcp-Method`,
`Mcp-Name`, `Last-Event-ID`, and any `Mcp-Param-*` carry exactly one value. Repeating one lets
the server and an intermediary read different values from the same request — the SEP-2243
routing headers exist precisely so a gateway can decide without parsing the body, which only
holds while both views agree. Repeating `MCP-Protocol-Version` is a downgrade: the server
negotiates the first value while a proxy reading the last one believes a newer revision applied.

Duplicates are rejected even when both values are identical, since an intermediary can still
disagree about whether the field is singular. Repeatable headers (`Accept`, `Cookie`, …) are
untouched.

**Mirrored headers without `MCP-Protocol-Version: 2026-07-28`.** `Mcp-Method`, `Mcp-Name` and
`Mcp-Param-*` are only compared against the body by the `2026-07-28` revision. A request naming
an older version — or omitting the header entirely — would carry them uninspected, so
`Mcp-Method: tools/list` could clear a gateway while the body ran `tools/call`. The mirrors were
introduced by `2026-07-28`, so no legitimate older client sends them.

## I/O engine

`NettyIoEngine` selects the Netty transport:

| Engine | OS | Runtime dependency |
|---|---|---|
| `AUTO` (default) | any | picks best available, in order below |
| `IO_URING` | Linux 5.9+ | `netty-transport-native-io_uring` |
| `EPOLL` | Linux | `netty-transport-native-epoll` |
| `KQUEUE` | macOS / BSD | `netty-transport-native-kqueue` |
| `NIO` | any | none (bundled) |

`AUTO` detection order: io_uring → epoll → kqueue → NIO. Detection happens once and is cached; the chosen engine is logged at startup:

```text
Netty I/O engine: KQUEUE
```

Native transports are optional runtime dependencies — `tachyon-core` itself depends only on the portable NIO transport. To enable a native transport, add the matching jar with your platform classifier (via [os-maven-plugin](https://github.com/trustin/os-maven-plugin)):

```xml
<build>
    <extensions>
        <extension>
            <groupId>kr.motd.maven</groupId>
            <artifactId>os-maven-plugin</artifactId>
            <version>1.7.1</version>
        </extension>
    </extensions>
</build>

<profiles>
    <profile>
        <id>netty-native-linux</id>
        <activation>
            <os><name>linux</name></os>
        </activation>
        <dependencies>
            <dependency>
                <groupId>io.netty</groupId>
                <artifactId>netty-transport-native-epoll</artifactId>
                <version>${netty.version}</version>
                <classifier>${os.detected.classifier}</classifier>
                <scope>runtime</scope>
            </dependency>
        </dependencies>
    </profile>
    <profile>
        <id>netty-native-mac</id>
        <activation>
            <os><family>mac</family></os>
        </activation>
        <dependencies>
            <dependency>
                <groupId>io.netty</groupId>
                <artifactId>netty-transport-native-kqueue</artifactId>
                <version>${netty.version}</version>
                <classifier>${os.detected.classifier}</classifier>
                <scope>runtime</scope>
            </dependency>
        </dependencies>
    </profile>
</profiles>
```

See [`examples/weather-mcp/pom.xml`](https://github.com/tachyonmcp/tachyon/blob/main/examples/weather-mcp/pom.xml)
for a complete working setup.

Requesting an explicit engine whose transport is not on the classpath (or not supported by the OS) throws `UnsupportedOperationException` at startup, with Netty's unavailability cause in the message:

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/NetworkOptions.java#config_io_engine -->
```java
.network(n -> n.ioEngine(NettyIoEngine.EPOLL)) // fails fast on macOS
```

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinConfiguration.kt#config_kotlin_io_engine -->
```kotlin
network { ioEngine = NettyIoEngine.EPOLL }
```

## Session

Configured via `session { }` / `SessionConfig.Builder`. Stateless is a property of the **server**,
not of a session — a stateless server simply keeps no sessions, and that is the default.
**Configuring a session option is the opt-in**: setting `sessionTtl`, `janitorInterval`,
`sessionStore`, `sessionEventStore` or `sessionIdGenerator` turns sessions on by itself. `enabled()`
turns them on with the defaults, and `stateless()` writes the opt-out down. A stateless server keeps
no session state: `SessionStore.noop()` and `SessionEventStore.noop()` persist nothing. The three
lines below are alternatives, not one chain:

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/SessionAlternatives.java#config_session_alternatives -->
```java
.session(s -> s.sessionTtl(Duration.ofMinutes(5)))   // sessions on, custom TTL
.session(s -> s.enabled())                           // sessions on, all defaults
.stateless()                                         // explicitly stateless (the default)
```

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinConfiguration.kt#config_kotlin_session_alternatives -->
```kotlin
session { sessionTtl = 5.minutes }   // sessions on, custom TTL
session { enable() }                 // sessions on, all defaults
stateless()                          // explicitly stateless (the default)
```

Turning sessions off while a session option is configured is the one contradiction the API still
accepts, and it fails fast: `IllegalStateException` at build time.

| Option | Default | Description |
|---|---|---|
| `enabled` | `false` | Server-side sessions are off by default (stateless server). Configuring any option below enables them; `enabled()` (Java) or `enable()` (Kotlin) enables them with defaults; `stateless()` on the server builder is the explicit opt-out. The boolean `SessionConfig.Builder.enabled(boolean)` overload and the Kotlin `enabled` property are deprecated |
| `sessionTtl` | `30s` | Idle sessions are evicted after this duration |
| `janitorInterval` | `5s` | Janitor sweep interval; controls how often expired sessions are checked |
| `sessionEventStore` | in-memory when enabled, no-op when off | Experimental custom session event store |
| `sessionStore` | in-memory when enabled, no-op when off | Experimental immutable session snapshot store |
| `sessionIdGenerator` | `sess_<uuid>` | Custom hook for deriving session ids from the initialize `HttpRequest` (headers/URI) |

Live `Session` objects remain internal and process-local. `SessionStore` persists immutable,
transport-free `SessionSnapshot` values. `SessionEventStore` persists replay events. These
experimental stores enable restart recovery, but do not distribute live sessions or transport
connections between nodes.

A persistent implementation can use the session ID as its key and encode the complete snapshot
as its value. `create` is an atomic put of the snapshot with the `ownerKey` it is given, `find` decodes the value, `compareAndSet` is a conditional
replace, `touch` conditionally extends the matching generation's expiry, `terminate(SessionKey)` removes
only the matching generation, and `terminate(SessionKey, long)` is a conditional delete that removes
the snapshot only while its generation and revision still match, for example
`DELETE … WHERE session_id = ? AND generation = ? AND revision = ?`. Every write within a generation
must increment the revision, so a key and a revision identify one snapshot version.
The default `terminate(SessionKey, long)` checks with `find` and then calls `terminate(SessionKey)`,
so a write between the two calls is lost. Override it with one atomic conditional delete to close
that window.
`SessionSnapshot#ownerKey()` identifies the caller that created the session, or is `null` for an
anonymous one (see [authentication](authentication.md#how-it-runs)). `create(SessionKey, String, Instant)`
receives it, and every later snapshot of the generation carries it unchanged. Persist and return it as
part of the snapshot: a store that drops it restores the session as anonymous, and the session then
refuses its own authenticated creator. A store written before 1.1 must add the `ownerKey` parameter
to `create`.
Store implementations must make these operations thread-safe.
Operations execute synchronously and may perform I/O. Tachyon invokes them outside transport
event-loop threads. Implementations must be thread-safe.

Store failures answer `500`: a failed `find` on `POST`/`GET` gives "Session lookup failed"; on
`DELETE`, a failed `find` or `terminate` gives "Session termination failed". A failed `terminate` still closes the local
session, its SSE connection, and in-flight waiters; idle expiry logs the failure and moves on.
Idle expiry is local to each node: the janitor closes the idle runtime but terminates the snapshot
only when this node wrote its current revision or the snapshot has expired, through the
conditional `terminate(SessionKey, long)`. A node that restored the session and keeps it active is
not cut off by the node it left, even when its write races the janitor.
The snapshot stays restorable on any node until its `expiresAt`. Expiry is an idle TTL, not an
absolute deadline: activity on a node that restores the snapshot refreshes it through
`SessionStore.touch`, so an active session can outlast the original TTL after a failed `DELETE`.
Sessions apply to protocol versions up to `2025-11-25`;
`2026-07-28` has no protocol-level sessions.

## Runtime

Configured via `runtime { }` / `RuntimeConfig.Builder`.

| Option | Default | Description |
|---|---|---|
| `shutdownGracePeriod` | `5s` | Shared time budget to drain admitted requests through handler completion and transport finalization, then terminate the executor on `close()`; `ZERO` interrupts immediately |
| `requestTimeout` | `60s` | Timeout for pending requests sent to the client |
| `clock` | `Clock.systemUTC()` | Clock for task timestamps and TTL/expiry checks; set a fixed or controllable clock in tests |

Shutdown rejects new dispatches while draining, answering them with `503 Service Unavailable`. The executor remains available for asynchronous continuations during the grace period. Subscriptions, extensions, sessions, and event storage are torn down after draining completes or the grace period expires. Unfinished asynchronous stages can outlive that deadline.

`close()` blocks its calling thread until draining finishes, and draining needs the I/O event loops to flush in-flight responses — so calling it from an event loop throws `IllegalStateException` rather than stalling for the whole grace period.

## Observability

Configured via Java `ObservabilityConfig.Builder` / Kotlin `observability { }`. Slow-request
diagnostics and payload capture are off by default. Observation listeners are empty by default.

| Option | Default | Description |
|---|---|---|
| `slowRequestLogging` | `false` | Enable slow-request diagnostics (handler watchdog + slow-POST logging) |
| `slowRequestThreshold` | `10s` | Requests exceeding this duration produce a `warn` log when logging is enabled |
| `listener` | none | Registers a passive `ObservationListener` (spans, metrics, logs) |
| `payloadCapture` | all off | Opt-in request/response/exception content capture |

See [Observability](observability.md) for the `ObservationListener` contract, the payload
capture policy's individual toggles, and the bundled OpenTelemetry integration.

Turning `slowRequestLogging` on activates two diagnostics:
- **Handler watchdog** — a scheduled timer logs `"Handler slow"` at `debug` level when a handler exceeds the threshold
- **Slow-POST logging** — `completePostRequest` logs `"Slow POST response"` at `warn` level when the full request cycle exceeds the threshold

Both share the same threshold and are silenced at default (flag off, zero overhead).

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/ObservabilityServer.java#config_observability -->
```java
var server = TachyonServer.builder()
    .observability(o -> o.slowRequestLogging().slowRequestThreshold(Duration.ofSeconds(5)))
    .port(8080)
    .build();
server.start();
```

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinObservabilityMain.kt#config_kotlin_observability -->
```kotlin
TachyonServer(port = 8080) {
    observability {
        slowRequestLogging(threshold = 5.seconds)
    }
}
```

Use `observability(...)` in Java and `observability { }` in Kotlin. The older `monitoring`
aliases are deprecated for removal — migrate any code still calling them.

## Security

`security(...)` in Java configures per-request [authentication](authentication.md). Without a
provider no authentication handler is installed and the request path is unchanged.

| Option | Default | Description |
|---|---|---|
| `bearerToken(configurer)` | — | Requires an OAuth 2.1 bearer token on every HTTP request and publishes the [OAuth metadata](authentication.md#discovery) clients use to get one. `configurer` sets `resource`, `authorizationServers`, `scopesSupported` and `verifier`. `resource` is the server's canonical URI, the audience a token must name: absolute `https` (`http` only for loopback), no fragment, no query, no trailing slash, never taken from request headers. `authorizationServers` (at least one) are the issuers clients may use: `https`, no query, no fragment. `scopesSupported` (optional) are plain scope tokens, never `offline_access`. `verifier` returns a `VerifiedToken` with the token's expiry and audience, which Tachyon enforces. Streams close at the token's expiry. Anything missing or invalid throws `IllegalArgumentException` when you configure it |
| `authenticationProvider(provider)` | — | Authenticates every HTTP request head with your own provider |
| `accessPolicy(policy)` | `permitAll()` without authentication; **required** with it | Which tools, resources, resource templates and prompts a caller may see. A refused feature is not listed and answers like an unknown one on every path. Building a server that authenticates without one throws `IllegalStateException`; choose `AccessPolicy.permitAll()` on purpose. See [access policy](authentication.md#access-policy) |
| `authenticationTimeout` | `10s` | Longest a request waits for the provider; then `503` with `Retry-After`, no challenge, and the connection closes. Must be positive. Keep `readerIdleTimeout` above it |

## Identity

`info { }` sets the `serverInfo` returned by `initialize` (name, version, title, etc.); `.name(String)` is a top-level shortcut. See [quickstart](../quickstart.md) for a full example.

## Capabilities

Configured via `capabilities { }` / `CapabilitiesConfig.Builder`. Each MCP capability has its own
config type, nested under `capabilities`: `tools` and `prompts` share `FeatureConfig`
(`mode`, `listChanged`, `pageSize`); `resources` uses `ResourcesConfig` (adds `subscribe`). Tasks are
not a capability setting: register [`TasksExtension`](../extensions/tasks.md), which advertises the
`tasks` capability from its connector.

| Sub-config | Fields | Default |
|---|---|---|
| `tools` / `prompts` (`FeatureConfig`) | `mode`, `listChanged`, `pageSize` | `AUTO`, `false`, `50` |
| `resources` (`ResourcesConfig`) | `mode`, `listChanged`, `pageSize`, `subscribe` | `AUTO`, `false`, `50`, `false` |
| — | `completions`, `logging` | `AUTO`, `false` |

`mode`:
- **`AUTO`** (default) — advertised only once a handler of that type is registered. No config needed for the common case.
- **`ON`** — advertised from `initialize`, even with zero handlers registered yet (needed for dynamic registration + `list_changed` after startup).
- **`OFF`** — never advertised, **and registration becomes a no-op**: `tools().register(...)`, `resources().register(...)`, and `prompts().register(...)` are silently skipped (logged at `debug`).

<!-- snips: ../../examples/doc-examples/src/main/java/dev/tachyonmcp/docs/running/configuration/CapabilitiesServer.java#config_capabilities -->
```java
var server = TachyonServer.builder()
    .capabilities(c -> c
        .tools(FeatureConfig.builder().mode(Mode.ON).listChanged(true).build())
        .resources(ResourcesConfig.builder().mode(Mode.ON).subscribe(true).build())
        .completions()
        .logging())
    .port(8080)
    .build();
server.start();
```

In Kotlin, `completionsMode` replaces the Java `.completions()` shortcut:

<!-- snips: ../../examples/doc-examples/src/main/kotlin/dev/tachyonmcp/docs/running/configuration/KotlinCapabilitiesMain.kt#config_kotlin_capabilities -->
```kotlin
TachyonServer(port = 8080) {
    capabilities {
        tools { mode = Mode.ON; listChanged = true }
        resources { mode = Mode.ON; subscribe = true }
        completionsMode = Mode.ON
        logging = true
    }
}
```

Java also keeps the pre-nesting flat setters and convenience shortcuts (`.tools()`,
`.tools(listChanged)`, `.noTools()`, `.toolsPageSize(n)`, and the `resources`/`prompts`
equivalents) — they mutate the same nested sub-config, so chaining still works:
`c.tools().toolsPageSize(20)` sets `mode = ON` and `pageSize = 20` on the same `FeatureConfig`.

## Advanced

| Option | Description |
|---|---|
| `threadFactory(ThreadFactory)` | Thread factory for the server-owned thread-per-task executor (default: `Thread.ofVirtual().name("tachyon-vt-", 0).factory()`) |
| `pipelineCustomizer(Consumer<ChannelPipeline>)` | Hook to mutate the Netty pipeline after MCP handlers are installed |
| `json(cfg -> cfg.inputSchemaValidator(...).outputSchemaValidator(...))` | Custom JSON Schema validators |

## Examples

Runnable servers, each built in CI:

| Example | Language | Shows |
|---|---|---|
| [`echo-kotlin`](https://github.com/tachyonmcp/tachyon/tree/main/examples/echo-kotlin) | Kotlin | Smallest viable server: `buildServer { }`, in-DSL and post-build tool registration |
| [`weather-mcp`](https://github.com/tachyonmcp/tachyon/tree/main/examples/weather-mcp) | Java | Tool with progress and elicitation, static and async resources, template, prompt, completions, sessions, OpenTelemetry |
| [`weather-mcp-kotlin`](https://github.com/tachyonmcp/tachyon/tree/main/examples/weather-mcp-kotlin) | Kotlin | The same surface through the Kotlin DSL, with kotlinx.serialization |
| [`mcp-java`](https://github.com/tachyonmcp/tachyon/tree/main/examples/mcp-java) | Java | `@Tool`/`@Resource`/`@Prompt` annotations via `McpJavaAnnotationProvider` |
| [`langchain4j-mcp`](https://github.com/tachyonmcp/tachyon/tree/main/examples/langchain4j-mcp) | Java | LangChain4j `@Tool` methods returning records as `structuredContent` |
| [`mcp-skills`](https://github.com/tachyonmcp/tachyon/tree/main/examples/mcp-skills) | Java | `SkillsExtension` with classpath and filesystem registries |
| [`temporal`](https://github.com/tachyonmcp/tachyon/tree/main/examples/temporal) | Java | MCP tasks backed by Temporal workflows |

The standalone servers read `HOST`, `PORT` and `ALLOWED_HOST` from the environment; Temporal is
a library and test example. See
[`examples/README.md`](https://github.com/tachyonmcp/tachyon/blob/main/examples/README.md) for
the per-example commands.

For a single file that exercises every builder option in one place, see
[`ConfigReference.java`](https://github.com/tachyonmcp/tachyon/blob/main/.agents/skills/tachyon-mcp/resources/java/ConfigReference.java).
It is compiled as part of the build, so it cannot drift from the API.

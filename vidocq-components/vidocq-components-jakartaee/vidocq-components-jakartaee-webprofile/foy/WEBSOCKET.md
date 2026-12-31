# Jakarta WebSocket 2.2 in Foy — design

Status: lot 1 delivered on 2026-11-14 in Vidocq/chappe#83, Vidocq/foy#100 and Vidocq/vidocq#567.
It was accepted with Vaadin `@Push(transport = WEBSOCKET_XHR)`: 10 minutes idle, pushes received, a foreign
origin refused with 403. The design was approved on 2026-11-14. Tracking issue:
[Vidocq/vidocq#65](https://codefloe.com/Vidocq/vidocq/issues/65). Web Profile plan:
`vidocq/WEB-PROFILE.md` (WebSocket 2.2, target 1.1.0).

## 1. Intent

Foy implements Servlet 6.1 on Chappe. Chappe speaks RFC 6455, but no Vidocq brick
implements the Jakarta WebSocket API, so a web application cannot open a WebSocket
through the standard API.

The first consumer is a Vaadin Flow application (`VidocqTools/forge-dashboard`) running on
Vidocq 0.4.0-SNAPSHOT with `@Push`. Vaadin pushes through Atmosphere, and Atmosphere does
WebSocket only when the container publishes a `jakarta.websocket.server.ServerContainer`
as the `ServletContext` attribute of the same name. Foy publishes none today, so Vaadin
falls back to long polling, which the maintainer does not want.

The longer-term goal is Jakarta WebSocket 2.2 for the Web Profile 11 (1.1.0): annotated
endpoints generated at build time, encoders and decoders, the client API, and the
official TCK.

## 2. Goals, non-goals, anti-goals

Goals of the whole effort, delivered in three lots (§4):

- A Jakarta WebSocket 2.2 server implementation in the Foy reactor, on Chappe's RFC 6455
  support.
- A Vidocq runtime extension that brings it, and the Vaadin extension depending on it, so
  `@Push` uses WebSocket without the application adding anything.
- Lot 3 ends with the official Jakarta WebSocket 2.2 TCK passing.

Non-goals:

- WebSocket over HTTP/2 (RFC 8441 extended CONNECT). The handshake is HTTP/1.1 only, as
  Foy's `HttpServletRequest.upgrade()` already is.
- Compression extensions (`permessage-deflate`). Chappe has none; `getInstalledExtensions()`
  is empty.
- Running on another servlet container. The implementation depends on Foy (§3).

Anti-goals (a failure even if it works):

- A second RFC 6455 codec in Foy. Framing, masking, UTF-8 validation and the close
  handshake stay in Chappe, which is fuzzed and covered by the threat model.
- Runtime reflection outside Foy's documented fallbacks, platform threads, or
  `ThreadLocal` in what Foy ships (enforced by `foy-architecture-tests`).
- Foy's other modules learning about WebSocket beyond one transport hook (§5.2).

## 3. Approaches considered

1. **A module in the Foy reactor, on Chappe's WebSocket (chosen by the maintainer).**
   The spec's Servlet integration (the `ServerContainer` attribute, the `HttpSession` and
   the user principal of the handshake, security constraints on the handshake) is
   already Foy's; Foy's TCK harness is there; Chappe's hardened codec is reused; no new
   repository to bootstrap, so the first SNAPSHOT comes quickly. Cost: it runs on Foy
   only.
2. **A new brick on the portable `HttpServletRequest.upgrade()`**, parsing frames itself
   over `WebConnection`, as Tomcat does. Runs on any Servlet 6.1 container, but duplicates
   Chappe's codec and its security surface, and needs a new repository, a name and a CI
   bootstrap. Rejected for the anti-goal above.
3. **A new brick plus a Chappe engine adapter** (the `cassini-chappe` pattern). Keeps a
   dedicated repository and Chappe's codec, but is the most pieces to assemble, for
   portability nobody asked for. Rejected.

Runtime wiring, chosen by the maintainer: a dedicated extension,
`vidocq-runtime-foy-websocket-extension`, like the Ibarra and Bodoni extensions, so a
servlet application without WebSocket does not load the `jakarta.websocket` modules. The
existing `vidocq-runtime-vaadin-extension` depends on it. The alternative, the servlet
extension always bringing WebSocket as Tomcat and Jetty do, was declined.

## 4. Lots

| Lot | Content | Exit |
|---|---|---|
| 1 | The programmatic server API Atmosphere uses, with the Chappe changes of §5.7; the runtime extension; a SNAPSHOT on maven.vidocq.dev | Vaadin `@Push(transport = WEBSOCKET_XHR)` in `vidocq:run`: a 101 on `/VAADIN/push`, the page stays connected more than 5 minutes without activity, then receives a push |
| 2 | `@ServerEndpoint` endpoints generated at build time (APT) and at deployment (Class-File API) for jars compiled without the processor; encoders and decoders; `@PathParam`; CDI injection in endpoints under Vidocq. Design: §9 | The integration test of the assembled runtime with an annotated endpoint, compiled with and without the processor |
| 3 | The client API, on a client that Chappe's WebSocket module (`chappe-websocket`, out of `chappe-api` since Vidocq/vidocq#685) gains; the official TCK runner under `-Ptck` and its convergence. Design: §10 | official TCK green |

This document designs lot 1 (§5), lot 2 (§9) and lot 3 (§10).

## 5. Lot 1 design

### 5.1 What Atmosphere needs (verified)

Vaadin 25.3.2 pulls `com.vaadin.external.atmosphere:atmosphere-runtime:3.0.5.slf4jvaadin1`
(its `-jpms` variant is the automatic module `com.vaadin.external.atmosphere.runtime`; it
reads `jakarta.websocket` once that module is in the boot layer). Read from its sources
(`JSR356AsyncSupport`, `JSR356Endpoint`, `JSR356WebSocket`):

- `ServletContext.getAttribute("jakarta.websocket.server.ServerContainer")`: null makes
  Atmosphere throw and fall back to long polling.
- `ServerContainer.addEndpoint(ServerEndpointConfig)` with `ServerEndpointConfig.Builder`,
  for `servletPath`, `servletPath/` and the URI templates `servletPath/{path0}` up to
  `servletPath/{path0}/…/{path4}`. With Vaadin mapped on `/*`, the servlet path is empty
  and `/VAADIN/push` matches `/{path0}/{path1}`. `getInstalledExtensions()` is passed back
  to `extensions(...)`.
- Atmosphere's own `Configurator`: `getEndpointInstance(Class)` and
  `modifyHandshake(...)` are paired through a `ThreadLocal`, so **both must run on the same
  thread, for the same handshake**. Either order works.
- `ServiceLoader.load(ServerEndpointConfig.Configurator.class)`: Atmosphere only checks
  that a container default configurator exists, and the API's `Configurator` default
  methods delegate to it. Foy must `provides` one.
- `HandshakeRequest.getHttpSession()` (cast to `HttpSession`) and `getHeaders()`.
- `Session`: `isOpen()`, `getRequestURI()` (its path must contain the context path and the
  servlet path: Atmosphere derives `pathInfo` from it), `getQueryString()`,
  `getUserPrincipal()`, `isSecure()`, `setMaxIdleTimeout`, `setMaxTextMessageBufferSize`,
  `setMaxBinaryMessageBufferSize`, `addMessageHandler(Class, MessageHandler.Whole)` for
  `String` and `ByteBuffer` (it falls back to the one-argument
  `addMessageHandler(MessageHandler)` only when the two-argument method is missing),
  `close()` and `close(CloseReason)`.
- `getAsyncRemote().sendText(String, SendHandler)`,
  `getAsyncRemote().sendBinary(ByteBuffer, SendHandler)`, `setSendTimeout(long)`.
- `EndpointConfig.getUserProperties()` read for
  `jakarta.websocket.endpoint.remoteAddress` / `localAddress` (lazily; null is tolerated).
- Whole messages only. Chappe's model (complete messages in, unfragmented messages out) is
  enough for Vaadin.

### 5.2 Modules and the transport hook

- **`foy-api`** gains a transport-neutral package `io.vidocq.jakartaee.foy.spi.websocket`: an
  `HttpUpgradeHandler` subtype that asks the bridge for a WebSocket takeover instead of a
  raw connection, a listener of connection events (open, text, binary, ping, pong, close,
  error) and a peer handle (send text, binary, ping, pong, close, `isOpen`, remote address,
  secure). It does not name Chappe: `foy-api` stays transport-free.
- **`foy-core`**: in `ChappeServletBridge.upgraded(...)`, an upgrade handler of that
  subtype is answered with Chappe's `WebSocketUpgrade` (handler adapted to the listener,
  the negotiated subprotocol, the handshake request) instead of a `ConnectionUpgrade`;
  `foy-chappe` builds that answer (`WebSocketTakeover`, moved out of `foy-core` on 2026-12-30).
  Everything before stays as it is: security constraints, filters, `requestDestroyed`.
  Foy tracks these connections per context, so an undeploy closes them with a 1001 (Going
  Away) Close frame as it closes raw upgraded connections today, and calls `destroy()` on the
  handler. Both happen before the application's `contextDestroyed`: the undeploy delivers
  `onClose` itself once the Close is sent, without waiting for the peer (BUG-20261114-08), with
  1006 and its reason, not the 1001 of the frame: the container closed it (§5.4 "Close.").
- **`foy-websocket`** (new, Java module `io.vidocq.jakartaee.foy.websocket`): the Jakarta WebSocket
  implementation. It requires `jakarta.websocket` (the API it implements, at `compile`
  scope per the ecosystem rule; `jakarta.websocket.client` comes transitively),
  `jakarta.servlet` and `io.vidocq.jakartaee.foy.api`. Not `chappe-api`, not `foy-core`. It provides
  a `jakarta.servlet.ServletContainerInitializer`, a
  `jakarta.websocket.server.ServerEndpointConfig.Configurator` (the container default),
  and the `io.vidocq.jakartaee.foy.spi.gen.WebComponent` that lets Foy instantiate its upgrade
  handler without reflection (the `upgrade(Class)` path goes through the context's
  component factory).
- **Endpoint instances without reflection.** The spec's container default
  `Configurator.getEndpointInstance` calls the no-argument constructor. Foy already has a
  tiered component factory for that (generated companion, Class-File hidden factory, CDI
  through `CdiWebComponents`, the logged reflective tier last), so `foy-api` gains a small,
  transport-neutral instantiation hook that the context exposes, and the default
  configurator uses it. `getEndpointInstance(Class)` receives no context, so
  `foy-websocket` binds the current context in a `ScopedValue` around the configurator
  calls of the handshake (§5.3 step 6), never a `ThreadLocal`. Lot 2's CDI injection in
  endpoints goes through the same hook.
- **`foy-architecture-tests`** covers the new module: its allowed dependencies, no
  reflection, no platform thread, no `ThreadLocal`.

### 5.3 Deployment and handshake

1. The initializer's `onStartup` creates one `ServerContainer` per `ServletContext`, sets
   the attribute, and registers a filter on `/*` for the `REQUEST` dispatch, after the
   application's filters (`isMatchAfter = true`, as Tomcat's `WsFilter`).
2. `addEndpoint` is accepted during deployment and afterwards, because Vaadin may
   initialise Atmosphere at the first request. Adding a path already registered throws
   `DeploymentException` (Atmosphere expects that). Lot 3 revisits this if the TCK
   requires a stricter rule.
3. The filter passes through any request that is not a WebSocket upgrade or whose path,
   relative to the context, matches no endpoint. Matching follows the spec's precedence:
   an exact path beats a template; among templates, the longest literal prefix segment by
   segment wins. A path has no empty segment, except a trailing `/` on a path without
   variables (Tomcat's `UriTemplate` rule): Atmosphere registers `/VAADIN/push/` beside
   `/VAADIN/push`. That trailing `/` is a literal empty segment, so `/a/b/` matches only
   `/a/b/`, and a variable never matches it.
4. On a match it validates the handshake (RFC 6455 §4.2.1): `GET`, HTTP/1.1, `Upgrade:
   websocket`, a `Connection` header holding the `upgrade` token, a `Sec-WebSocket-Key`
   that decodes to 16 bytes (else 400), `Sec-WebSocket-Version: 13` (else 426 with
   `Sec-WebSocket-Version: 13`), `Configurator.checkOrigin` (false gives 403). The
   container default `checkOrigin` is the origin policy of §5.3.1.
5. It negotiates the subprotocol (`getNegotiatedSubprotocol`); extensions negotiate to none.
6. On the request thread, in this order: `modifyHandshake(sec, request, response)`, then
   `getEndpointInstance(endpointClass)`. Both on the same thread, as §5.1 requires.
7. It calls `request.upgrade(...)` with the takeover handler, configured with the endpoint
   instance, the config, the path parameters and the handshake data. Chappe writes the 101
   (`Sec-WebSocket-Accept`, subprotocol) and runs the frames.

Chappe's `WebSocketUpgrade` writes only its own headers today, so headers added by
`modifyHandshake`, by application filters, or a session cookie created during the
handshake would be dropped. Lot 1 lets `WebSocketUpgrade` carry extra response headers,
validated as `ConnectionUpgrade` validates its own (§5.7), and Foy passes the response
headers the application set, the session cookie included.

#### 5.3.1 Origin policy (cross-site WebSocket hijacking)

Decided by the maintainer: same-origin by default, opened by configuration only.

- A browser handshake whose `Origin` does not match the server is refused with 403 and a
  WARNING naming the refused origin, so a Vaadin page silently falling back to long
  polling shows up in the log.
- The same origin is the same scheme, host and port. The server side is the scheme of the
  connection (`https` when `HttpServletRequest.isSecure()`, `http` otherwise) and the host and
  port of the request's single `Host` line, a `Host` without a port standing for the default
  port of the connection's scheme; a request with no `Host` or several refuses every origin
  not listed. A TLS server thus refuses a page of its own host served over plain HTTP, which a
  network attacker can rewrite (BUG-20261219-47; opt-in before, BUG-20261214-28).
- Behind a TLS-terminating proxy the request must reach Foy as secure: Foy reads no
  forwarding header, the Vidocq runtime does for a proxy in `vidocq.http.proxy.trusted`.
  An undeclared proxy that forwards over plain HTTP makes every browser handshake an
  `https://` origin on a cleartext connection, refused. The opt-out
  `io.vidocq.foy.websocket.require-same-scheme=false` (Vidocq:
  `vidocq.websocket.require-same-scheme=false`, which also leaves Chappe's
  `WebSocketOrigins.requireSameScheme()` off the native routes) compares host and port only,
  a `Host` without a port then standing for the default port of the origin's scheme. A
  handshake refused for its scheme says so in its WARNING and names that setting
  (`io.vidocq.foy.websocket.require-same-scheme.setting-name` lets a runtime name its own key).
- A handshake without `Origin` (a non-browser client) is accepted: hijacking needs a
  browser, and browsers always send it.
- Opening is configuration, never code: a comma-separated list of origins
  (`https://admin.example.com, http://localhost:5173`), or `*` for all.
  - Foy: the context init parameter `io.vidocq.foy.websocket.allowed-origins`
    (`web.xml` `<context-param>` or `ServletContext.setInitParameter` from an initializer).
  - Vidocq: the key `vidocq.websocket.allowed-origins`, read at start (not frozen at
    build), which the runtime extension turns into that init parameter.
  - A malformed entry stops the deployment, naming the key.
- An application `Configurator` that overrides `checkOrigin` still decides for its own
  endpoints, as the spec requires.
- The same policy, the same default and the same Vidocq key apply to Chappe's native
  WebSocket routes (`Router.Builder.webSocket`, exposed by
  `vidocq-runtime-chappe-webserver-extension`). This closes finding F-06 of the
  workspace's `CYBER_SECU.md`. It changes the behaviour of an existing Chappe route that
  is opened from another origin, so Chappe's migration notes say so.

### 5.4 Session and remote endpoints

- **Threads.** Chappe calls back on the connection's virtual thread, one event at a time;
  `Endpoint.onOpen`, the message handlers, `onClose` and `onError` run there, so an
  endpoint instance never sees two threads at once. One exception: the `onClose` (1006) of a
  session an undeploy closes runs once the undeploy's 1001 Close went out: on the virtual
  thread the undeploy closes that session on (all sessions at once), or, when a callback in
  progress returns after that Close, on the connection's thread as soon as it returns. It
  precedes `contextDestroyed` unless that callback outlives the undeploy's 2 s, and nothing
  follows it: no message read once the undeploy closed the session is delivered. Every callback runs with the
  application's class loader as context class loader, as raw upgrades do
  (`WebConnectionImpl`). No CDI request or session context is active in a callback in
  lot 1: the handshake request has ended (lot 2 decides). Vaadin with
  `WEBSOCKET_XHR` sends client-to-server messages over XHR, which are ordinary requests.
- **Session data.** A unique id. `getRequestURI()` as the handshake's full request URI
  (context path included, query string included), its path the one the container matched and
  authorized (context path, servlet path and path info, percent-encoded), never the raw target
  (BUG-20261210-15), built from the `Host` header: a `Host`
  that is not `host[:port]` (the grammar of §5.3.1's origins: a name, an IPv4 address or a
  bracketed IPv6 literal, a port up to 65535) would move the path of that URI away from the
  one matched and authorized, so it refuses the handshake with 400. `getQueryString()`,
  `getRequestParameterMap()`, `getPathParameters()`, `getUserPrincipal()` and
  `getHttpSession()` (on the handshake request) captured at handshake. `isSecure()`,
  `getProtocolVersion()` = `13`, `getNegotiatedSubprotocol()`,
  `getNegotiatedExtensions()` empty, `getContainer()`, `getOpenSessions()` (the open
  sessions of the same endpoint config). `getUserProperties()` is a per-session copy of the
  config's user properties, with the remote address under
  `jakarta.websocket.endpoint.remoteAddress`.
- **Message handlers.** `addMessageHandler(Class, Whole)` for `String` and `ByteBuffer`
  (and `byte[]`); at most one text and one binary handler, a second one throws
  `IllegalStateException`. The one-argument form resolves the handler's type argument by
  reading its class's `Signature` attribute with the Class-File API (no reflection), and
  throws `IllegalStateException` when it cannot (a lambda). `MessageHandler.Partial` gets
  each frame of a fragmented message as a part, and a message of one frame as its last part.
  A message larger than the session's maximum closes with a 1009 Close frame, which `onClose`
  hears too: the TCK asks for it (`maxLengthFailsTest`). The session holds nothing of a
  message in parts, so the maximum bounds each part, not their sum.
- **Sends.** `getBasicRemote()` sends block until written (`sendText`, `sendBinary`,
  `sendPing`, `sendPong`; `sendObject` for `String`, `ByteBuffer`, `byte[]` and boxed
  primitives, other types through the encoders of the endpoint, §9.7). `getAsyncRemote()` keeps a per-session FIFO drained by
  one virtual thread started on demand, so async sends are never reordered nor concurrent,
  and each `SendHandler` hears its own `SendResult`; with a send timeout, a send not written
  in time fails its `SendResult` and closes the session with a 1001 Close frame (`onClose`:
  1006); the sends that wait behind it, and every later one, fail at once, without waiting for
  the close to get past the write in progress. The sends that wait behind the one being
  written are bounded (BUG-20261210-12): 10,000 sends and 16 MiB by default (a character of
  text counting as one byte; context parameters `io.vidocq.foy.websocket.max-queued-sends` and
  `io.vidocq.foy.websocket.max-queued-bytes`, `0` or less for no limit). A send beyond them
  fails with an `IOException`, the sends that wait fail with it, and the session closes with
  1001 `send queue full` (`onClose`: 1006): its peer does not read what it is sent. A send is
  always accepted when nothing waits, whatever its size. The bytes that wait in all the sessions
  of the container are bounded together (BUG-20261219-48, `SendBudget`): 256 MiB by default
  (context parameter `io.vidocq.foy.websocket.max-total-queued-bytes`). A send beyond closes the
  same way the session that holds the most: another one when it holds more than the sender, the
  sender's own otherwise.
- **Idle timeout.** `setMaxIdleTimeout(ms)`: no incoming nor outgoing frame for that long
  closes with a 1001 Close frame (`onClose`: 1006). No platform thread for the timer. Default
  two minutes, the container's own (BUG-20261210-11; it was `0`, none, so a client that
  completed a handshake and stayed silent held its socket and a thread for ever): a session
  quiet for half of it is pinged, and closed at its end if the peer sent nothing since. A
  browser answers the ping by itself, so an idle Vaadin page stays connected; the pong of that
  ping reaches no pong handler. Context parameter `io.vidocq.foy.websocket.idle-timeout`
  (milliseconds, `0` for none) sets it; a timeout the application sets
  (`setMaxIdleTimeout`, `setDefaultMaxSessionIdleTimeout`) is the plain one, with no ping.
  Chappe has its own idle bound on a WebSocket connection (60 s, a live peer kept open by its
  pings). A timeout the application sets replaces that bound, through
  `WebSocketPeer.idleTimeout`: twice the timeout plus the time since the session's last frame,
  and 10 s (`Duration.ZERO`, no bound, for `0` or less; Foy counts a new timeout from the call,
  Chappe from its last activity), so that Chappe neither ends a session before a longer timeout nor cuts one the
  application left without a timeout (BUG-20261210-52). Chappe pings at half its bound, after
  Foy's timer closed the session: the application's timeout still sends no ping, and Chappe's
  bound is a backstop. The container's own default, the context parameter's included, leaves
  Chappe its bound.
- **Limits.** `getDefaultMaxTextMessageBufferSize()` and the binary one default to 64 KiB
  (Atmosphere sets its own when configured). The session gives them to Chappe through
  `WebSocketPeer.maxMessageSize` (the binary limit, or 3 bytes per character of the text
  one), which refuses a larger message from its frame header (BUG-20261203-20 of Chappe).
- **Close.** `close(CloseReason)` maps to Chappe's `sendClose`; `onClose(Session, CloseReason)`
  carries the reason of the side that closed first, as Jakarta WebSocket 2.2 §2.1.5 asks
  (decided by the maintainer on 2026-11-15, "respecte la spec", BUG-20261115-08; Foy used to
  report the code of its own Close frame):
  - the peer closed first: the code and reason of the peer's Close frame;
  - the container closed first: 1006 (`CLOSED_ABNORMALLY`, never sent on the wire) with a
    reason naming the cause, so the endpoint tells a remote close from a local one; the
    Close frame keeps its own code and the same reason, and goes out before `onClose`:

    | Cause | Close frame | `onClose` reason |
    |---|---|---|
    | undeploy | 1001; none when it cuts a connection whose Close a send holds back (BUG-20261115-01) | `the application is stopping` |
    | idle timeout | 1001 | `idle timeout` |
    | send timeout | 1001 | `send timeout` |
    | `onOpen` throws | 1011 | `onOpen failed` |
    | protocol violation Chappe detects in the peer's frames | 1002 or 1007 | `protocol error: ` and Chappe's message |
    | a callback throws an `Error` (a message handler) | 1011 | `callback failed: ` and the throwable |

    A message over the maximum is the exception: `onClose` hears the 1009 and the reason of
    the Close frame, whether the session or Chappe refused it.

    The session applies the rule to the closes it initiates (timeouts, `onOpen`); the
    takeover to the undeploy, and to the closes Chappe initiates after the `onError` of a
    failure, which Chappe reports with 1005 (no code of the peer's). Every reason fits the
    123 bytes of a Close reason. `onClose` hears the reason of the Close frame that went out:
    an `onOpen` that fails once the undeploy closed the connection (its 1001 sent, or the
    connection cut) hears `the application is stopping`, whether it threw an exception or an
    `Error`, and the 1011 never goes out. When `onOpen` failed first, the undeploy sends that
    1011 instead of its 1001: the first of the two to decide gives the frame and the reason;
  - the application closed first with `Session.close(...)`: the application's own code and
    reason, 1001 included. The rule of §2.1.5 names the container, not the application;
  - TCP cut with no Close first (a vanished peer, the server's stop before the undeploy):
    1006 with an empty reason.

  The side that closed first keeps its reason even when the peer then answers with another
  code or vanishes. Atmosphere handles the 1006 as it handled the 1001: its
  `DefaultWebSocketProcessor.allowedCloseCode` accepts a code up to 1001 or above 1005.

  The rule holds also when a Close of the peer, or the undeploy's, goes out between a local
  close's check that the connection is open and its send: `WebSocketPeer.close` (Chappe's
  `WebSocket.sendClose`) answers whether the call sent the Close frame, and the session and the
  undeploy give up their own reason when it answers that another Close came first. A close of
  the session under way or whose write failed keeps its reason against a bare cut; it yields to
  a Close of the peer read first, and to the undeploy when the undeploy's Close went out first
  or the undeploy cut the connection (the undeploy row: the stop is what ended the connection).
  A close of the session interrupted before it wrote anything never started: it leaves no
  reason behind, and a later close of the session still sends its frame.

  `onError` precedes `onClose` when a transport failure closes the session, except once an undeploy closed it: the
  server's stop cutting that closing handshake is not an error of the session; an exception from a message
  handler reaches `onError` and the session stays open.
- **Not in lot 1.** `connectToServer` (client API, lot 3) throws `DeploymentException` with
  a message naming lot 3. `ServerContainer.upgradeHttpToWebSocket` reuses steps 4 to 7 of
  §5.3 and landed in lot 1. The partial sends (`sendText(String, boolean)`) buffered the
  message until lot 3; they now write each part as a frame. No other message may go between
  two parts (RFC 6455 section 5.4): one of another thread waits for the last part, the
  asynchronous ones included; one of the thread that sends the parts would wait for itself,
  and gets the `IllegalStateException` the Javadoc allows (`SendTurn`). The last part may never
  come, and the thread that waits may be the one that reads the connection: a wait ends when the
  connection closes, and after 30 s in all, which closes the session with 1001 `send timeout`. `getSendStream()` and
  `getSendWriter()` still send one frame at `close()`.

### 5.5 Vidocq runtime

- `vidocq-runtime-foy-websocket-extension` in
  `vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee`, depending on the
  servlet extension and on `foy-websocket`; listed in `vidocq-runtime-bom`.
- `vidocq-runtime-vaadin-extension` depends on it.
- The key `vidocq.websocket.allowed-origins` (§5.3.1) is read at start and feeds both
  Foy (through the init parameter) and the native Chappe WebSocket routes of
  `vidocq-runtime-chappe-webserver-extension`.
- An integration test of the assembled runtime in module mode: an application registering
  an endpoint through `addEndpoint` with templates, connected with `java.net.http.WebSocket`.
- Docs: Vidocq's Vaadin page states that push uses WebSocket; `WEB-PROFILE.md` moves
  WebSocket to "in progress".

### 5.6 Tests (TDD)

- Unit tests in `foy-websocket`: template matching and precedence, handshake validation
  (each refusal and its status), session behaviour against a fake peer (handler
  registration rules, async FIFO, send timeout, idle timeout, close codes, size limit).
- Integration tests on a real Foy + Chappe deployment with the JDK client
  `java.net.http.WebSocket` (test scope, no new dependency): a 101 and an echo through
  `addEndpoint` with a five-level template; a configurator pairing `modifyHandshake` and
  `getEndpointInstance` through a `ThreadLocal` exactly as Atmosphere does; the
  `HttpSession` of the handshake; ordered async sends; a security constraint refusing the
  handshake; undeploy closing with 1001, and its `onClose` hearing 1006; a connection idle for longer than the
  server's HTTP `idleTimeout` staying open, which an upgraded connection leaves behind (Chappe's own WebSocket idle
  bound, `WebSocket.idleTimeout`, and the container's default idle timeout, kept alive by pings, are other tests:
  `TransportIdleTimeoutTest`, `KeepAliveTest`, `theDefaultIdleTimeout*`); the origin policy (same origin accepted, another refused
  with 403, no `Origin` accepted, the init parameter opening a listed origin and `*`); a
  session cookie and a `modifyHandshake` header present on the 101; a peer that stops
  reading or vanishes is cut by the idle timeout and `onClose` fires.
- In Chappe: the origin policy on native routes, the extra 101 headers, and a test for
  each of the two bugs, red before its fix.
- Acceptance (lot 1 exit): the forge-dashboard application, by the FORGE-DASHBOARD
  session, with the criterion of §4.

### 5.7 Delivery

- Branch `feat/websocket` in `chappe`, `foy` and `vidocq` (companion branches: each
  producer's `pr-validate` builds its consumers on that branch).
- Merge order `chappe`, `foy`, `vidocq`, each SNAPSHOT published on maven.vidocq.dev from
  `main` before the next merges. The FORGE-DASHBOARD session is told when the `vidocq`
  SNAPSHOT is published.
- Chappe changes in lot 1 (the maintainer allowed it), on a `feat/websocket` companion
  branch:
  - `chappe-api`: `WebSocketUpgrade` carries extra response headers for the 101 (§5.3);
    native WebSocket routes apply the origin policy of §5.3.1, its allowed origins coming
    from configuration;
  - `chappe-http`: writes those headers; fixes the two bugs below, each logged in
    Chappe's `BUG.md`, because Foy's idle and send timeouts cannot cut a dead connection
    without them:
  - after a server-initiated Close frame, the connection waits for the peer's Close
    without limit (the read loop reads the raw channel, the watchdog is not armed). Fix: a
    close-handshake deadline, after which Chappe closes TCP and reports 1006;
  - a frame write to a peer that stopped reading blocks without limit while holding the
    write lock, so `close()` blocks behind it. Fix: frame writes bounded by Chappe's
    `writeTimeout`, as HTTP responses are; a write past it closes the connection.

  The same bugs let a vanished client hold a socket and a virtual thread on any Chappe
  WebSocket route today. Merge order: `chappe`, then `foy`, then `vidocq`.
- Foy docs: `usage.adoc` (§HTTP Upgrade says WebSocket is not built yet), `reference.adoc`,
  `concepts.adoc`, `migration.adoc` and `internals.adoc` describe what lot 1 delivers and
  what it does not.

## 6. Decisions made by the designer (to check)

- The transport hook lives in `foy-api` as a transport-neutral SPI, so `foy-websocket`
  depends on neither Chappe nor `foy-core` (§5.2).
- The upgrade goes through the standard `HttpServletRequest.upgrade()` path, so security
  constraints, filters and request listeners apply to the handshake unchanged.
- `addEndpoint` stays open after deployment (§5.3 step 2).
- Default maximum message size 64 KiB; default idle timeout two minutes, kept alive by pings.
- Partial receive was emulated by delivering each whole message as one part, until the TCK asked for the frames
  (§5.4).
- Endpoint instances come from Foy's component factory through a `foy-api` hook reached
  with a `ScopedValue` during the handshake, not from reflection (§5.2).
- Callbacks run with the application's class loader; CDI contexts in callbacks wait for
  lot 2 (§5.4).
- The two `chappe-http` bugs of §5.7 are fixed in lot 1.
- `WebSocketUpgrade` gains extra handshake headers in lot 1 rather than lot 3, since
  `chappe-api` changes anyway for the origin policy.
- The origin check compares scheme, host and port, leaves the scheme aside when
  `require-same-scheme` is `false`, and accepts a handshake without `Origin` (§5.3.1).
- The 1006 of a close the container initiates (§5.4 "Close.") is applied where the close is
  known: by the session for the closes it initiates, and by the takeover in the SPI's
  `WebSocketListener.onClose` contract for the undeploy, a failed `onOpen` and the closes Chappe
  initiates on a failure (an `onError`, then a code other than 1006). Only the takeover knows
  the undeploy closed first, and its listener is the Jakarta session; the reason names the
  cause and is the Close frame's own when there is one (BUG-20261115-08). When the undeploy
  and a failed `onOpen` both close a connection, the reason of the Close frame that went out
  wins over the cause of the failure: the first of the two to decide claims the close
  (`WebSocketTakeover.firstClose`), and every later Close of the takeover repeats it, so the
  peer and the listener agree whichever thread sends first. The session sends no Close and
  leaves `onClose` to the transport when the transport's Close went out before an `Error`
  from `onOpen`.

## 7. Open for lots 2 and 3

- Answered in lot 3: the TCK needs real fragmentation, in and out (19 tests). Chappe hands the
  frames of a message to a handler that asks for them (`WebSocketHandler.takesParts`) and sends
  a message in parts (`WebSocket.sendTextPart`, `sendBinaryPart`); Foy's SPI carries both.
- An abort in Chappe's WebSocket API (`chappe-api` then, `chappe-websocket` since Vidocq/vidocq#685), cutting a WebSocket without a Close frame. Chappe's `close()`
  takes its write lock interruptibly: when it throws before its frame is written, it arms
  no close deadline and nothing cuts TCP, so a vanished peer keeps the socket and the
  session until Chappe's own teardown. No Foy close runs on a thread that may be
  interrupted: the undeploy closes each connection on a virtual thread of its own and sends
  the Close on another, which nothing interrupts, and Foy's timer and send threads never
  are. A close whose write fails without a cut still has no fallback.
- The client API: designed in §10. `java.net.http.WebSocket`, the first idea, does not give the
  headers of the response (§10.2).
- Annotated endpoints: one model of the endpoint shared by the annotation processor and the
  deployment-time Class-File reader, as Foy already does for servlets
  (`ClassFileDescriptorReader`, hidden factories).

## 8. Session ends and logouts (spec §7.2)

- The invalidation and the expiry of the `HttpSession` of an authenticated handshake close its
  WebSockets with 1008 (`the HTTP session ended`) since BUG-20261212-10; `logout()` without an
  invalidation does too (`the user logged out`) since BUG-20261212-11. Only the WebSockets of that
  HTTP session close: the same user's WebSockets under another session stay open, and an
  invalidation after the logout closes nothing again. A container login as another caller on a
  session that holds one logs the previous caller out first, closing its WebSockets the same way;
  a login again as the same caller keeps them. A failing `cleanSubject` of the authentication
  runtime still ends the login and tells the watches, then propagates.
- The Servlet API has no event for a logout that keeps the session, and `foy-websocket` depends on
  `foy-api` only, so `foy-api` carries `io.vidocq.jakartaee.foy.spi.session.SessionWatch`: an
  `HttpSessionListener` and `HttpSessionIdListener` with `loggedOut(HttpSession)`, which
  `HttpServletRequest.logout()` calls (`WebSecurity.loggedOut`, `HttpSessionImpl.forgetLogin`).
  The WebSocket container's `HttpSessionWatch` implements it.
- Foy tells a `SessionWatch` of each session creation, id change and end before the application's
  session listeners, and every session or attribute listener is told whatever the ones before it
  threw (the first `RuntimeException` rethrown at the end, an `Error` at once): an application
  listener cannot make the watch miss an event (BUG-20261216-02).
- A logout that runs after the handshake built its WebSocket session and before `onOpen`
  registered the watch closes it all the same, with 1008 (`the user logged out`), before or just
  after `Endpoint.onOpen` (BUG-20261219-49): the container counts the logouts of each live HTTP
  session, by id, the handshake reads that count, and the watch, once registered, compares.
- Still open: a logout that runs while the handshake request is between its authentication and
  the build of its WebSocket session (the filters, the configurator, the endpoint instance) is not
  seen, and that WebSocket keeps its principal; a logout on another node of a clustered `SessionStore` is not
  seen here; a Jakarta Security `@AutoApplySession` mechanism that identifies another caller on a
  session keeping one (Kerckhoffs replaces its session attribute) tells Foy nothing.

## 9. Lot 2 design

Status: approved by the maintainer on 2026-12-28. References are to the Jakarta WebSocket 2.2 specification, `WSC-x` being its assertions.

### 9.1 Goals and limits

A class annotated with `@ServerEndpoint` is found, checked, created with injection and called, with no reflection when
Foy's processor compiled it, and through the Class-File API when it did not. Encoders and decoders serve the annotated
and the programmatic endpoints.

Not in lot 2: `@ClientEndpoint` and the client API, the official TCK (lot 3); messages larger than memory, or parts on
the wire (a partial `@OnMessage` gets the whole message as one last part, as §5.4 says for handlers).

### 9.2 Approaches considered

| Approach | For | Against |
|---|---|---|
| **A. Companion at compile time, Class-File API at deployment** (chosen) | No reflection; the way Foy treats servlets | Two readers to keep in step (§9.4) |
| B. Companion at compile time only | One reader | A jar compiled without the processor does not work, the archives of the TCK included |
| C. Method handles found at start | One path | Against the rule of static generation |

### 9.3 The companion

`X$$FoyComponent`, which `foy-processor` already writes for a servlet, also implements a new interface of
`io.vidocq.jakartaee.foy.spi.gen` for an annotated endpoint:

```java
public interface AnnotatedEndpoint {
    EndpointDescriptor endpoint();
    Object call(int method, Object target, Object[] arguments) throws Throwable;
}
```

- `EndpointDescriptor` is a record of plain values: path, subprotocols, encoders, decoders, configurator, and the
  methods. A method has a kind (open, message, close, error), its `maxMessageSize`, its return type, and its parameters
  in order, each with a role (session, config, close reason, throwable, message, last part, path parameter and its
  name) and a type.
- `call` is a `switch` over the methods, each a direct call with casts. `foy-websocket` builds the arguments, so every
  conversion lives in one place, whatever wrote the companion.
- **`foy-api` names no type of `jakarta.websocket`**, and the application's module reads nothing new: it reads
  `foy-api` for its servlets' companions already.
- The processor also writes a plain companion for the encoders and the decoders (pull request 1), the configurators
  and the `ServerApplicationConfig`s (pull request 2), which the container creates (as BUG-20261223-40 did for `Endpoint`).

### 9.4 Two readers, one set of rules

- `foy-processor` reads the source model. For a class it did not see, `EndpointClassReader` of `foy-websocket` reads
  the class file, where the path, the coders and their types already have their checks, and `HiddenMethodCalls` of
  `foy-core` emits a hidden class that calls the methods through constant method handles, as `HiddenFactoryEmitter`
  does for a constructor. There is no reflective tier: a package that is neither open to `foy-core` nor exported
  refuses the endpoint, with the `opens` to write.
- A wrong endpoint is an error of the compilation in the first case, of the deployment in the second.
- **One corpus of endpoints, valid and invalid, runs through both readers** (`EndpointReadersTest`, in
  `foy-websocket`), and each must give the same descriptor or
  the same refusal. A rule added to one reader alone turns that test red.

What is refused:

- a path that is missing, malformed, or equivalent to another one (WSC-3.1.1-2, WSC-4.1.1-3);
- two `@OnOpen`, `@OnClose` or `@OnError`, or two `@OnMessage` of the same native type (WSC-4.4-3, WSC-4.6-3,
  WSC-4.7-4);
- a parameter or a return type the API does not allow, an object without a decoder or an encoder (WSC-4.7-1);
- a `@PathParam` that is neither a `String`, a primitive nor its boxed type (WSC-4.3-1), and a primitive one whose name
  is not in the path: it cannot be `null`;
- a `maxMessageSize` above `Integer.MAX_VALUE` (§4.7.1);
- a method, or a type of its signature, that the package of the endpoint cannot use: the companion lives there.

### 9.5 Deployment

- `WebSocketInitializer` handles `ServerEndpoint`, `Endpoint` and `ServerApplicationConfig` (`@HandlesTypes`), so the
  class index and the scan of Foy find them.
- Without a `ServerApplicationConfig`, every annotated endpoint found is deployed, and no programmatic one
  (WSC-6.2-3). With one or more, each receives the classes of its own archive, and the union of the answers is
  deployed (WSC-6.2-4, WSC-6.2-5).
- **A malformed endpoint stops the application** (WSC-5.2.1-3), with a message that names the class, the method and the
  rule. `addEndpoint` called later throws a `DeploymentException` and leaves the others in service.
- The scan leaves out, with a WARNING, a class that is not public and concrete (WSC-4.8.2); the processor warns of it
  too. A class that only inherits `@ServerEndpoint` is not one the scan finds: the class index holds the annotations a
  class declares.
- A class found by the scan and given to `addEndpoint(Class)` too is deployed once (§6.4 of the specification).
- A method annotated in a superclass of an annotated endpoint counts, unless the subclass overrides it without the
  annotation. §4.8 is not explicit on the first half: lot 3 checks it against the TCK.

### 9.6 Calls

An adapter, `AnnotatedEndpointAdapter extends Endpoint`, turns the callbacks of the session into calls of the
companion. The session, its threads, its closes and its limits stay those of §5.4.

- **Instance**: the configurator gives one per connection (WSC-3.1.7-1, WSC-5.1-1).
- **Path parameters** are converted at each call. A value that does not convert gives a `DecodeException` to the
  error method (WSC-4.3-6). An unknown name gives `null`, and
  `false` to a `Boolean`, as the constructor WSC-4.3-5 names does; the TCK counts on it (BUG-20261229-62).
- **Message**: a primitive or boxed parameter is built from the text (WSC-4.7-2); an object, by the first decoder of
  its type whose `willDecode` accepts. None accepts, or the decoder throws: `DecodeException` to the error method, and
  the session stays open.
- **`maxMessageSize`** bounds the messages of its native type for the session; a larger one closes with 1009
  (WSC-4.7.1-1). It is for whole messages (the Javadoc): on a method that takes parts, it only lets larger parts in.
- **Return value**: sent before the next message is read, through the encoder of its type if there is one, else as
  §5.4 sends objects. A failure goes to the error method.
- **Errors**: what a method throws goes to `@OnError` (WSC-5.2.2-2). Without one, or when it throws too, a WARNING
  names the endpoint and the error, at most one a minute and the others at DEBUG, since a client can repeat it. No log
  line quotes a message or a path parameter.

### 9.7 Encoders and decoders

- One instance per connection, created by Foy's component factory, `init` before `onOpen`, `destroy` after `onClose`.
- An encoder serves its type and the subclasses (WSC-4.1.2-1); the first of the list wins. An encoder declared for
  a primitive's boxed type replaces the default conversion.
- **One call at a time per encoder** (WSC-4.1.2): the asynchronous sends of a session and its blocking ones take the
  same lock while they encode, not while they write.
- `sendObject`, on both remotes, and `addMessageHandler` of a decoded type use them. An asynchronous send encodes on
  the calling thread: a failure is its result, and the queue counts the bytes of the message.
- **The coders come before what the container does by itself**, for a `String` or a `ByteBuffer` too: a decoder
  declared for `String` is not silently ignored. A decoder serves its exact type. A whole-message handler of a type
  decoded from both native types takes both; a partial one takes no decoded type.
- A coder that throws in `init` closes the session as a failed `onOpen` does (§5.4), and `onOpen` does not run. One
  that cannot be created refuses the handshake with 500.
- The type a coder declares is read from its class file (`TypeArguments`, which `HandlerTypes` uses too), at
  `addEndpoint`: a coder that gives no exact type is refused there, with a `DeploymentException`.

### 9.8 CDI

- **Injection and interceptors are required** (WSC-7.1.1-1). A build compatible extension gives a `@ServerEndpoint`
  class without a scope `@Dependent`, as `FoyWebExtension` does for a servlet. It names `jakarta.websocket`, so it lives in a
  new module, `foy-websocket-cdi`: an application without WebSocket must not load that API. It reaches the processor
  path through a new bundle, `vidocq-runtime-foy-websocket-extension-codegen`.
- **Scopes**: a `@Dependent` endpoint is one instance per connection, destroyed after `onClose`, `@PreDestroy`
  included. Foy drops the creational context today, so `ComponentInstantiator` gains a method that returns the instance
  with what destroys it (`createInstance`); the existing method stays. An `@ApplicationScoped` endpoint is one instance for all the
  connections, called by several threads, which the documentation says.
- **Contexts during a callback**: the specification says nothing. **A request context is active during each callback**,
  a new one each time, so that `@RequestScoped` beans, and what builds on them, work as in a servlet. No session
  context: the `HttpSession` may have ended. It applies to the programmatic endpoints too. `foy-core`, which has the
  `BeanManager`, provides it through a hook of `foy-api` (`inRequestContext`); without CDI, there is none. A
  `SendHandler` has one too. A callback within another, on the same thread, shares its context.
- **A programmatic endpoint declares its scope itself**: CDI does not discover a class without an annotation, and no
  extension can add one. An endpoint that a handshake created is destroyed too when the
  connection never opens: a request that failed after `upgrade`, a 101 that was not written
  (`WebSocketHandler.onHandshakeFailed` of Chappe), an undeploy meanwhile.
- **Foy destroys only what the connection owns**: a `@Dependent` instance, and not one that a configurator overriding
  `getEndpointInstance` returned, which it may share. It does so after the `SendHandler` of the send in progress.

### 9.9 Pull requests

Each one can merge alone, and leaves `main` usable.

| | Content | Proof |
|---|---|---|
| 1 | Encoders and decoders on the programmatic endpoints (§9.7) | Unit tests; round trips with the JDK client |
| 2 | Companion, rules at compile time, scan, adapter (§9.3 to §9.6) | The corpus through the processor; end-to-end tests of each kind of method |
| 3 | Endpoints compiled without the processor (§9.4) | The same corpus and the same end-to-end tests through the class files |
| 4 | CDI, the Vidocq extension and its bundle, documentation, `WEB-PROFILE.md` (§9.8) | Integration test of the assembled runtime, and of its image |

Between the pull requests 2 and 3, the scan left out an endpoint compiled without the processor, with a WARNING.

### 9.10 To measure

In `BENCH.md`, before and after:

- the start of a Vaadin application, where `@HandlesTypes` may scan more jars (pull request 2): done, no difference
  seen (`vidocq-runtime/BENCH.md`, 2026-12-28);
- the cost of the request context on small messages (pull request 4): done, about 0.1 µs for each callback and no
  difference in throughput (`vidocq-runtime/BENCH.md`, 2026-12-28). It does not become a setting.

### 9.11 Decisions made by the designer (approved on 2026-12-28)

- The request context during the callbacks, for the programmatic endpoints too, Vaadin's push included (§9.8).
- An endpoint that is malformed stops the whole application, not only itself: the specification asks for it (§9.5).
- The annotated methods of a superclass count (§9.5).
- A message no decoder accepts leaves the session open (§9.6).

## 10. Lot 3 design

Status: approved by the maintainer on 2026-12-29. References are to the Jakarta WebSocket 2.2 specification and its Javadoc.

### 10.1 Goals and limits

An application opens WebSocket connections with `connectToServer`, to a programmatic endpoint or a `@ClientEndpoint`
class, inside a Foy application or in a plain JVM. Foy then passes the official TCK, which tests that client as much as
the server: each exchange goes through `ContainerProvider.getWebSocketContainer()` of the implementation under test.

Not in lot 3:

- `permessage-deflate`: the specification requires no extension, and the tests read so far accept that none is negotiated;
- HTTP and SOCKS proxies, redirects, answering a 401: neither the specification nor the TCK asks for them. An
  application sends its `Authorization` header from `beforeRequest`;
- WebSocket over HTTP/2 (RFC 8441), and one connection shared by several sessions, which §3.2.3 leaves optional;
- messages larger than memory, as on the server (§5.4). If a TCK test needs them, §7 says where the change goes;
- the certification itself (Vidocq/vidocq#874).

### 10.2 Approaches considered

| Approach | For | Against |
|---|---|---|
| A. `java.net.http.WebSocket` (the plan of §4 until now) | Little code | Gives no access to the headers of the 101, which `HandshakeResponse.getHeaders` returns and two TCK tests check. Refuses the `Sec-WebSocket-Extensions` header and the close codes 1002, 1003, 1007, 1009 and 1012. Checked on Java 25 |
| **B. A client in `chappe-websocket`** (chosen on 2026-12-29) | One codec, already hardened, for both sides; a client for applications without Foy | Changes code the server runs on: §10.10 measures it |
| C. A client of Foy's own | Chappe unchanged | A second implementation of RFC 6455 to harden and maintain |

### 10.3 The client of Chappe

`WebSocketClient`, in `io.vidocq.transport.chappe.websocket`, opens a connection and runs a `WebSocketHandler` on it, the interface
the server side uses. A builder takes the URI, the headers, the subprotocols, an `SSLContext`, the two timeouts, and
two hooks: one sees the request's headers before they are sent, the other the status and the headers of the response.

**Handshake** (RFC 6455 §4.1):

- `ws` and `wss` only, no fragment. HTTP/1.1, on a socket of its own; ALPN offers nothing else.
- **`wss` always checks the certificate and the host name.** Without an `SSLContext`, it uses the JVM's default one. The
  specification reads a `null` context as an insecure connection (§3.2.3): here the scheme of the URI decides, and a
  `wss` URI never goes out in clear.
- The hook may change every header but the ones the handshake rests on: `Host`, `Upgrade`, `Connection`,
  `Sec-WebSocket-Key` and `Sec-WebSocket-Version` are written by Chappe. Names and values are checked as the server
  checks its own, so none can carry a line break.
- The connection fails when the status is not 101, when `Upgrade`, `Connection` or `Sec-WebSocket-Accept` is wrong, when
  the server picks a subprotocol nobody asked for, or when it accepts an extension: Chappe implements none.
- **Bounds against a hostile server**: 10 s to connect, 10 s for TLS and the response together, 16 KiB for the
  response's head. Both timeouts are settable. Every failure closes the socket.

**Frames**: the reader and the writer take a role. A client masks each frame with a fresh key of a `SecureRandom`, on a
copy: the application's buffer is never modified. It refuses a masked frame with 1002, as the server refuses an unmasked
one. Everything else is shared: message size, idle timeout, ping budget, close handshake, abort. The one difference is
the end: the server closes TCP first (RFC 6455 §7.1.1), so the client waits for it, no longer than the server waits today.

**Threads**: one virtual thread per connection reads and runs the handler, as on the server. Virtual threads do not keep
a JVM alive: a `main` that returns ends its connections, which the documentation says.

**Logs and messages** name the scheme, the host and the port, never the user info, the path, the query or a header: a
token often travels there.

### 10.4 The hook in Foy

`foy-websocket` keeps no dependency on Chappe. `foy-api` gains, in `io.vidocq.jakartaee.foy.spi.websocket`, a
`WebSocketConnector` that opens a connection from plain values and gives its events to a `WebSocketListener`, through
a `WebSocketPeer`: the types the server side uses already. `foy-chappe` implements it on Chappe's client, through the
takeover of the server side: the same order of events, the same close codes, and the undeploy that closes the
connections. Both were in `foy-core` until 2026-12-30, which then brought Chappe's engine with it; `foy-chappe` gives
them to the deployment through `WebSocketTransport`. No project of its own: it would save nothing (decided on
2026-12-29). An application finds the connector as a `ServletContext` attribute, a plain JVM as a Java service, with
its `META-INF/services` file for the class path. Without `foy-chappe`, `connectToServer` throws a
`DeploymentException` that names it.

### 10.5 Which container answers

- **Inside an application**, `ContainerProvider.getWebSocketContainer()` returns its `ServerContainer`, the one instance
  §2.1.7 asks for (WSC-2.1.7-1), found by the context class loader. The map is filled at the deployment, emptied at the
  undeploy after the application's `contextDestroyed`, and keeps no class loader alive. Two applications on the same loader
  get the last one deployed.
- **Elsewhere** (a plain JVM, the TCK's test JVM), it returns a new container without server endpoints.
- `FoyServerContainer` holds 736 lines and would take both roles. What they share (defaults, sessions, `connectToServer`)
  moves to `FoyWebSocketContainer`, which `FoyServerContainer` extends. `FoySession` reads a small description of its
  connection instead of the servlet handshake: a client has no `HttpSession`, no `Principal` and no path parameter.
- In a plain JVM no servlet context gives the `ComponentInstantiator`: `foy-core` provides one as a Java service, without
  CDI, with the companions and the hidden calls of §9.4. `foy-chappe` provides the
  connector the same way: such a client needs it, with `foy-core` behind it, and the Servlet API on its path.

### 10.6 `connectToServer`

- It returns after `onOpen`, so a handler registered there misses no message. When `onOpen` fails, the session closes with
  1011, as on the server, and the method returns that closed session.
- **Exceptions follow the Javadoc**: `DeploymentException` for an endpoint or a configuration that is wrong, before any
  connection; `IOException` for the network, TLS and an answer that does not open a WebSocket. A server that answers with
  another status than 101 gives a `DeploymentException` whose message holds the status: the Javadoc reads as an
  `IOException`, but the TCK asks for this one (`urimatching`, `noMatch4ACDETest`).
- `beforeRequest` receives a mutable map whose names ignore case. `afterResponse` runs for each complete response, a refusal
  included, and an exception of either fails the connection.
- The extensions of the configuration are sent, as §3.2.2 asks. A server that accepts one fails the connection (§10.3).
- **During the deployment** of the application it throws `IllegalStateException`, as the Javadoc says: until its listeners
  have run, the server does not answer, and a connection to itself would wait for its timeout.
- `getOpenSessions` returns the open sessions of the same endpoint class in the same container.
- The two timeouts have no setting in the API: the user properties of the configuration
  `io.vidocq.foy.websocket.client.connect-timeout` and `io.vidocq.foy.websocket.client.handshake-timeout`, in
  milliseconds, change them.
- At the undeploy, the client sessions the application opened close with 1001, as the server's do.

### 10.7 `@ClientEndpoint`

- The companion, the descriptor, the two readers and their corpus are those of §9.3 and §9.4. `foy-processor` and
  `EndpointClassReader` learn the annotation: no path, a `ClientEndpointConfig.Configurator`, and a refusal of
  `@PathParam`, which has no path to name.
- A class with neither a companion nor an accessible package is refused, with the `opens` to write.
- One configurator per logical endpoint (Javadoc of `ClientEndpoint`), so one per call of `connectToServer`.
- The variants that take an instance check its class and call it. Foy did not create it, and does not destroy it.
- **CDI**, for the variants that take a class: injection, interceptors, request context in each callback, and destruction as
  in §9.8. `foy-websocket-cdi` gives a `@ClientEndpoint` without a scope `@Dependent`. The Javadoc says that a given
  instance gets no injection.

### 10.8 The TCK

- 737 tests, JUnit 5 and Arquillian, in a client JVM that deploys a WAR. The jars of Maven Central miss the `web.xml` and
  signature files some tests read, so `install-tck-websocket.sh` installs those of the Eclipse bundle.
- A new project, `foy-websocket-tck`, runs them under `-Ptck`, with a script like the Servlet one's and a private
  repository. It uses the Arquillian container of `foy-tck`, which becomes a test jar, not a copy.
- The signature test runs too. `ci.tck.command` of Foy runs both suites, so that the nightly build covers it.
- **No test is excluded without an entry in `BUG.md`**, and a test believed wrong is a challenge to file, not an exclusion.
- **No TCK test uses TLS**: `wss`, the host name check and the bounds of §10.3 need tests of their own.

### 10.9 Pull requests

Each one can merge alone, and leaves `main` usable.

| | Content | Proof |
|---|---|---|
| 1 | Chappe: `WebSocketClient`, the two roles of the codec (§10.3) | Unit tests; round trips with Chappe's server and with the JDK's client on the unchanged server; a hostile server (slow, endless head, wrong accept, masked frames); TLS with a wrong host name; the response parser in `chappe-fuzz`; the measures of §10.10 |
| 2 | Foy: the hook, the containers, `connectToServer`, `@ClientEndpoint` (§10.4 to §10.7, without CDI) | The corpus through both readers; end-to-end tests against Foy, in an application and in a plain JVM; the Servlet TCK |
| 3 | CDI, the Vidocq extension and its bundle, documentation, `WEB-PROFILE.md` | Integration test of the assembled runtime, and of its image |
| 4 | The TCK runner, and the fixes until it is green (§10.8) | 0 failure, 0 unexplained skip; the nightly run |

If the fixes of pull request 4 are large, they go first, in pull requests of their own.

### 10.10 To measure

In Chappe's `BENCH.md`, before and after pull request 1: the server's throughput and latency on small and large messages,
which must not change; then the client's cost of masking, and of a `SecureRandom` key per frame.

### 10.11 Decisions made by the designer (approved on 2026-12-29)

- `wss` without an `SSLContext` uses the JVM's default context, and never goes out in clear (§10.3).
- `connectToServer` throws `IllegalStateException` while the application deploys: a startup listener cannot open a connection
  (§10.6).
- A refusal of the server is an `IOException`, as the Javadoc says, and not a `DeploymentException`. Reversed in pull
  request 4: the TCK asks for a `DeploymentException` (§10.6).
- A client in a plain JVM needs `foy-chappe` and the Servlet API: no separate light client (§10.5).

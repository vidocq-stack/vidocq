# Chappe — Bug Registry

Format: one bug per dated section, with a short id, symptom, minimal repro,
cause hypothesis, and status.

---

## BUG-20270102-07 — `writeTimeout` cut a client that read steadily but slowly: Linux wakes a blocked write only once a third of the send buffer is free

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-write-timeout-progress)
- **Module**: `chappe-http` (`ConnectionWatchdog`, `BoundedWrites`); every write bounded by `writeTimeout` goes through
  one of them: HTTP/1.1 (plaintext, TLS, `sendfile` of a file body), HTTP/2 and gRPC (`Http2FrameWriter`, the gRPC
  client's included), WebSocket frames and upgraded connections (`TimedWriteChannel`), the TLS engine's own records.
- **Symptom**: a client reading a large response steadily, but slower than about 1.4 MiB per `writeTimeout`, was cut
  although it made progress: about 47 KiB/s at the default of 30 s. Found by the flaky
  `Http2WriteTimeoutTest.aSlowButProgressingReaderIsNotCut` (PR #1642; test fixed in #1643): at 640 KiB/s one 16 KiB
  write waited 2.2 s, over its bound of 2 s.
- **Minimal repro**: `SlowReaderWriteTimeoutTest` (HTTP/1.1: a body in memory, a file, TLS) and
  `Http2WriteTimeoutTest.aReaderSlowerThanTheKernelWakesAWriteIsNotCut`: a 6 MiB body read 64 KiB every 50 ms
  (1.28 MiB/s) with `writeTimeout` 500 ms; each was cut once the kernel buffers filled, at about 4.2 MiB.
  `WriteProbeTest` reproduces it without a socket.
- **Cause**: once the send buffer is full, Linux wakes a blocked write (`EPOLLOUT`) only when free space reaches half of
  what is queued, about a third of the buffer: 1.4 MiB on loopback, where the 64 KiB MTU sizes the buffer at 2 MiB
  from the start (the buffer grows to `net.ipv4.tcp_wmem`, 4 MiB by default). The socket takes bytes long before, but
  the write parked on it is not told; the deadline of the write fired first. Measured in a standalone program, 16 KiB
  blocking writes to a reader of 64 KiB every 100 ms: longest write 2,271 ms; at 64 KiB/s, 22.0 s.
- **Options measured**: writes split into 1 KiB calls change nothing (longest write 2,267 ms): the threshold is on the
  buffer, not on the write. A cap on `SO_SNDBUF` lowers the threshold with the buffer (208 KiB, the default
  `net.core.wmem_max`: 302 ms at 640 KiB/s), costs nothing on loopback (2,425–2,518 MiB/s against 2,444–2,499 MiB/s
  with autotuning, 4 GiB flat out) but limits every connection to its buffer per round trip on a real link (416 KiB
  in flight: about 4 MiB/s at 100 ms), and still cuts a reader slower than the buffer's third per timeout.
- **Fix**: the write is probed while it waits. Every quarter of `writeTimeout`, at most every second
  (`ConnectionWatchdog.probeNanos`), the watchdog unparks the writing thread; on a virtual thread the JDK parks the write
  with `LockSupport` and tries it again after any wake-up, as a spurious one may come at any time, so the write returns
  with what the socket took and the next write arms a new deadline. A socket that takes nothing parks it again, and
  the deadline fires at `writeTimeout` as before: a client that stopped reading got no write back in 6 s of probes
  every 100 ms. Measured: longest write 201 ms at 640 KiB/s (probe every 100 ms), 1.0 s at 64 KiB/s (every second);
  the same on a `java.net.Socket` stream (gRPC client), 2,250 ms without, 202 ms with; loopback throughput with a reader
  that keeps up unchanged (2,469–2,510 MiB/s), since the probe only runs while a write waits. Every figure of this
  entry: BENCH-20270102-01 (`chappe-bench/tools/WriteWakeup.java`).
- **Not fixed**: the client's own kernel lets bytes through in steps of its receive window, which the server cannot see
  below: measured on loopback with an autotuned receive buffer, 128 KiB, so the longest write is 128 KiB divided by the
  client's rate (4 s at 32 KiB/s, 16 s at 8 KiB/s, 31 s at 4 KiB/s). At the default of 30 s the slowest client never
  cut reads about 4.4 KiB/s, where it was about 47 KiB/s. A write made from a platform thread is not probed: the JDK
  polls the socket in the kernel there, and the wake-up does not reach it. The server runs every connection on a
  virtual thread.

## BUG-20270102-06 — a static file was checked by its path, then reopened by its path: a file replaced by a link in between was served

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-static-file-open-once)
- **Module**: `chappe-files` (`StaticFileHandler`), `chappe-api` (`FileBody`, `OpenFile`, `OpenFiles`, `ServerConfig`),
  `chappe-http` (`HttpResponseWriter`, `Http2Connection`), `chappe-core`
- **Symptom**: the filesystem source of `StaticFileHandler` compared the real path of a file with the real path of its
  root, then handed the lexical path to everything that reads the file: the size, the body (`FileBody`, sent by
  `HttpResponseWriter.transferFile` or read through `asInputStream`), the in-memory cache and the hash of a sidecar's
  tag. Each opened it again by that path, following links, so a file of the served directory replaced by a link to a
  file outside it between the check and one of those openings was served.
- **Minimal repro**: `StaticFileHandlerOpenOnceTest.aFileReplacedByALinkToAFileOutsideTheRootAfterItWasFoundIsNotServed`
  and `aSidecarReplacedByALinkAfterItWasFoundIsNotServed` (the body read the file the link names), and
  `StaticFileOpenOnceTest.aFileReplacedByALinkAfterItWasFoundIsSentAsItWasOverHttp1` (the zero-copy path).
- **Cause**: the check and the use named the file by path twice, and the second lookup followed links.
- **Fix**: the source opens the file once, right after the check, on its real path and without following a link at the
  last segment (`OpenFile.open`), and everything reads that descriptor: the size, the cache, the tag, the body
  (`OpenFile.body()`, sent by `transferTo` from the held channel, or read by position). A link inside the root that
  points inside it still works. The open file is counted from that moment, against the 16 files of an HTTP/2 connection
  (`Http2Connection.MAX_OPEN_FILE_BODIES`, BUG-20270101-106) and against a new `maxOpenFiles` of the server (256 by
  default, `Server.Builder.maxOpenFiles(int)`, `vidocq.http.max-open-files`, `-1` for no limit), through
  `Request.openFiles()`; a request that finds no place free gets `503` with `Retry-After: 1` at once, holding nothing.
  The descriptor is closed by `Body.release()` on every exit of the response (end, failed write, reset stream, closed
  connection), by the close of the stream of its body, and at once for a `304`, a cache entry or a failed lookup.
- **Behaviour change**: a server that holds more than 256 static files open at once, for all its connections, answers
  `503` for the others (raise `maxOpenFiles`, or `-1`); `ServerConfig` gains a component (the 19-argument constructor
  stays), `Server.Builder` a method with a default that throws, `Request` a method with a default (unlimited),
  `ForwardingRequest` forwards it. Documented in the reference, configuration and what's-new pages.
- **Not fixed**: the file is opened by its real path, so a directory of that path swapped for a link after the check
  is followed (Java has no `openat` that refuses a link at each segment); the last segment is. The `Last-Modified` is
  read from the path after the opening, not from the descriptor (Java has no `fstat` of a channel): it may describe a
  file that replaced the opened one, whose bytes are still those of the checked file. A `Body.ofFile(path)` of an
  application keeps opening its path when it is sent (BUG-20270101-106 bounds its descriptors by connection only).

## BUG-20270102-01 — a WebSocket route built with the API left the scheme of the server's own origin aside

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-websocket-origin-scheme-default)
- **Module**: `chappe-websocket` (`WebSocketOrigins`)
- **Symptom**: `WebSocketOrigins.sameOrigin()`, the default of `WebSocketRoutes.webSocket(pattern, handler)`, and
  `WebSocketOrigins.parse(list)` compared the host and the port of the server's own origin, not its scheme. A Chappe
  server used alone, without the Vidocq runtime (which compares the scheme by default, BUG-20261219-47), let a page
  served over plain HTTP from the same host and port open a WebSocket of its TLS listener, with the user's cookies.
- **Minimal repro**: `WebSocketOriginsTest.theSchemeIsComparedByDefault` and
  `WebSocketRouteOriginTest.theServerOriginOnTheOtherSchemeIsRefusedByDefault`, `WebSocketOriginTest.anHttpOriginOfTheSameHostGets403OnTlsByDefault`:
  `http://a:8443` with `Host: a:8443` on a secure connection was allowed before the fix.
- **Cause**: the scheme check was opt-in (`requireSameScheme()`), because a TLS-terminating proxy that forwards over
  plain HTTP sends `https://` origins on a cleartext connection. The runtime turned it on; the API did not.
- **Fix**: `sameOrigin()` and `parse` compare the scheme, as `requireSameScheme()` did. `hostAndPortOnly()` is the
  explicit, documented way back to host and port only, for a server behind a TLS-terminating proxy that is not
  declared trusted; `WebSocketOrigins.read` gives it for `websocket.require-same-scheme=false`. The refusal `WARNING`
  names `WebSocketOrigins.hostAndPortOnly()` when no setting was named. `requireSameScheme()` stays, to turn the check
  back on. **Behaviour change**: a route built with the API behind such a proxy is refused until the proxy is declared
  trusted or its policy calls `hostAndPortOnly()`. The Vidocq runtime key `vidocq.websocket.require-same-scheme` and
  Foy's policy decide as before.
## BUG-20270102-02 — the access log believed the forwarding headers of every loopback, private or link-local peer

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-access-log-trusted-proxies)
- **Module**: `chappe-api` (`Filter.accessLog`), `chappe-cli` (`chappe serve`)
- **Symptom**: without a CIDR list, `Filter.accessLog` read `X-Forwarded-For`, `X-Real-IP`, `X-Forwarded-User` and
  `Gap-Auth` from any peer on a loopback, private or link-local address. Every client of an intranet, of a container
  network or behind a NAT or an L4 balancer that rewrites the source address then chose the address and the user
  written for its requests, and `chappe serve` had no setting to narrow it (follow-up of BUG-20270101-111, which
  documented it).
- **Minimal repro**: `AccessLogTrustedProxyTest.noForwardingHeaderIsBelievedWithoutADeclaredProxy`: a request from
  `10.1.2.3` with `X-Forwarded-For: 203.0.113.9` and `X-Forwarded-User: mallory` was logged as `203.0.113.9 - mallory`.
- **Cause**: the default of the trusted-proxy test was a range of addresses, not a declaration of the deployment.
- **Fix**: no proxy is trusted by default: `accessLog(sink)` and an empty list log the socket address and no user.
  `chappe serve` takes `--trusted-proxies` (comma-separated CIDRs) and `logging.trusted-proxies` (a list or a
  comma-separated string); the flag replaces the key, and an invalid CIDR stops the start naming the setting.
  **Behaviour change**: a deployment behind a proxy on a private address must now name the proxy to read the
  forwarded address and user in its log; docs and what's-new say so.
## BUG-20270102-03 — the HTTP/2 request bodies a client left unread were bounded per connection, not per client or server

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-h2-unread-request-body)
- **Module**: `chappe-http` (`Http2Connection`, `Http2Stream`, `Http2RequestBodyBudget`)
- **Symptom**: a stream queues its request body until the handler reads it, and kept it until its response ended. A
  client whose response is slow to read (windows opened a few bytes at a time) kept every unread body of its streams
  for as long as the responses lasted, up to the 1 MiB connection window on each connection: with the connection
  limit per address, about 1 GiB of heap for one address, and the connection limit of the server, about 10 GiB.
- **Minimal repro**: `Http2RequestBodyBudgetConnectionTest.anUnreadBodyIsDroppedOnceTheHandlerReturnedItsResponseNotWhenTheResponseEnds`
  (the budget still held 5,000 bytes while the response had not ended) and `aFramePastTheBudgetResetsItsStreamAndTheConnectionGoesOn`.
- **Cause**: the unread body was given back in `finishStream`, after `sendResponse` returned, and only the connection
  window bounded it; nothing bounded the connections of one address, or of the server, together.
- **Fix**: `dispatchStream` drops the request body (`Http2Stream.dropRequestBody`) as soon as the handler returned a
  response: the queued bytes go back to the connection window, the DATA that still arrives is dropped as it comes. The
  bytes a stream queues and nobody reads are charged to `Http2RequestBodyBudget`, shared per server (256 MiB,
  `io.vidocq.chappe.http2.requestBodyBudget`) and per client address (a quarter of it), as the gRPC inflate budget is;
  a frame past it resets its stream with `ENHANCE_YOUR_CALM`. The 1 MiB connection window stays. **Behaviour change**:
  a response body that reads the request body after the handler returned fails its read; an upload past the budget is
  reset.
## BUG-20270102-05 — at the connection limit, idle keep-alive connections kept every slot and the server accepted no one

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-evict-idle-at-limit, on top of fix/chappe-connection-prefix-limits)
- **Module**: `chappe-core` (`AcceptLoop`, `ChappeServer`, `ConnectionSlots`), `chappe-http` (`HttpConnection`)
- **Symptom**: a client that sends one keep-alive request a minute holds its connection slot for as long as it likes. At
  `maxConnections` the accept loop called no `accept()` until a connection ended, so ten such clients from ten
  addresses kept every other client waiting in the backlog.
- **Minimal repro**: `IdleEvictionTest.theConnectionThatWaitedLongestIsClosedForANewOne`: the third client got no answer
  before the fix; `AcceptLoopTest.atTheLimitTheLongestIdleConnectionIsClosedInsteadOfWaiting`.
- **Cause**: at the limit the loop only waited for a slot to be given back.
- **Fix**: at the limit the loop asks the server to close the HTTP/1.1 connection that has waited longest for its next
  request (`HttpConnection.idleSinceNanos`, `closeIfIdle`), looks again every 50 ms while none is idle, and goes on once a
  slot is free. `ConnectionShares.evictIdle`, `vidocq.http.evict-idle-connections` (`true` by default), turns it off. An
  HTTP/2 connection is never closed for it. **Behaviour change**: an idle keep-alive connection can be closed before its
  idle timeout when the server is full.
## BUG-20270102-04 — one client with ten IPv6 /64 prefixes, or ten IPv4 addresses, could take every connection of the server

- **Date**: 2027-01-02
- **Status**: FIXED (fix/chappe-connection-prefix-limits): the counting and the shrinking; closing the longest-idle keep-alive connections at the limit is a separate branch
- **Module**: `chappe-core` (`ConnectionSlots`, `AcceptLoop`), `chappe-api` (`ConnectionShares`, `ServerConfig`, `ServerLimits`)
- **Symptom**: a client was counted under its IPv4 address or its IPv6 /64 prefix, each with `maxConnectionsPerAddress`
  (1,000) of the 10,000 connections. A host with a routed prefix wider than /64 (256 /64 prefixes in a /56, 65,536 in
  a /48), or with ten addresses, held 1,000 on each and took every slot: the accept loop then waited for one to end and
  accepted no one.
- **Minimal repro**: `ConnectionSlotsSharesTest.theSlash64PrefixesOfOneSlash56ShareItsCeiling` and
  `theSlash56PrefixesOfOneSlash48ShareItsCeiling`: four /64 of one /56 all got a slot before the fix.
- **Cause**: the per-client count stopped at the /64, and its ceiling was the same whether the server was empty or had
  one slot left.
- **Fix**: an IPv6 client is also counted under its /56 and /48 with ceilings of their own (`ConnectionShares`: 2,000 and
  4,000), and the three ceilings fall in a straight line from 75 % of `maxConnections` held to 10 % of each at the
  limit, never below one. Settings: `vidocq.http.max-connections-per-ipv6-prefix-56`, `-48`,
  `vidocq.http.connection-share-shrink-from-percent`, `vidocq.http.connection-share-floor-percent`. The `WARNING` names
  the ceiling that refused the connection. **Behaviour change**: a client of an IPv6 /56 that holds more than 2,000
  connections, or of a /48 more than 4,000, is refused past them, and every client is refused sooner as the server fills.
## BUG-20270101-61 — the router resolved a `..` after a segment of path parameters alone as a Servlet container does not

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-router-path-order)
- **Module**: `chappe-api` (`PathNormalization.normalize`)
- **Symptom**: `PathNormalization` read `/x/;a/../y` as `/x/y`: the segment `;a` counted as a name, and the `..`
  removed it. A Servlet container drops the path parameters first, so `;a` is an empty segment to it; Foy then
  merges it and resolves `/y`, as Tomcat does. The router chose its route, mount and group filters on one path while
  a container behind a mount that keeps its prefix served another. An empty segment before a `..` (`/x//../y`) has
  the same two readings: RFC 3986 §5.2.4 keeps the empty segment and gives `/x/y`, a container that merges slashes
  gives `/y`.
- **Minimal repro**: `PathNormalizationTest.whatCannotBeResolvedWithinTheRootIsRefused` and
  `RouterNormalizedPathTest.whatDoesNotResolveIsRefusedBeforeAnyFilter`, cases `/x/;a/../admin/secret` and
  `/x//../admin/secret`: `/x/admin/secret`, then 404, before the fix.
- **Cause**: `normalize` resolved dot segments on the path as it came, while the path parameters are dropped later,
  by `routingKey`: the two steps ran in the opposite order from a Servlet container's (Servlet 6.1 §3.5.2).
- **Fix**: `normalize` refuses (400, before any filter) a `..` that follows an empty segment or a segment of path
  parameters alone, a `.` between them changing nothing; Servlet 6.1 §3.5.2 counts that sequence among the
  suspicious ones. No single reading holds for every container, so none is guessed. The case
  `/a/;x/../b -> /a/b` of `PathNormalizationTest`, which recorded the old reading, is now refused; `/a/b;x/../c`
  still resolves to `/a/c`, as it does in a container.
## BUG-20270101-62 — the routing key could hold an escape the request path did not, built from a lone `%`

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-routing-key-escapes)
- **Module**: `chappe-api` (`PathNormalization.routingKey`, `DefaultRouterBuilder.CompiledRouter.handle`)
- **Symptom**: `routingKey` keeps a `%` that starts no escape and decodes the escapes of unreserved characters
  after it, so `/%%32e%%32e/x` became the key `/%2e%2e/x`: an escape of a dot that `normalize` refuses in a path,
  but that it had not seen there. A `{param}` capture decoded from that key was `..`, and a handler that decodes the
  key again reads another path than the router did.
- **Minimal repro**: `PathNormalizationTest.aRoutingKeyThatWouldHoldAnEscapeThePathDidNotIsRefused`,
  `RouterMalformedEscapeTest.aPathWhoseRoutingKeyWouldHoldANewEscapeIs400`: the route `/files/{name}/{rest}`
  answered 200 with `name` = `..` for `/files/%%32e%%32e/x` before the fix.
- **Cause**: the key was not a fixed point: decoding `%32` next to a lone `%` made a new escape (`%2e`, or `%2F`,
  `%41` ...), which the checks of `normalize` had run before and the decode of a capture read as a second decoding.
- **Fix**: `routingKey` returns `null` when a `%` that starts no escape is followed in the key by two hex digits,
  and the router answers 400 before any filter. A lone `%` followed by anything else is kept as it came, so the
  routes, mounts, 404 and 405 of BUG-20261216-13 still see `/legacy%zz` and `/%zz`. The key is now the same when
  read again, and a capture is decoded once.
## BUG-20270101-63 — a WebSocket frame whose payload came slowly was bounded per read only

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-websocket-frame-deadline)
- **Module**: `chappe-websocket` (`WebSocketConnection`, `WebSocketFrameReader.MessageBudget`)
- **Symptom**: the open point of BUG-20261219-16. The message deadline started once the first fragment of a message
  was read whole, so a message of one frame, the first fragment while its payload was read, and each frame of a
  message taken in parts had none: a peer that sent the payload a byte at a time, each just under `readTimeout`,
  held the array the frame was read into (up to `maxMessageSize`) as long as it kept going. Each byte was activity,
  so the idle bound did not end the session either.
- **Minimal repro**: `WebSocketPartialMessageTest.aFrameWhosePayloadTricklesIsClosedAtTheDeadline` and
  `aFirstFragmentWhosePayloadTricklesIsClosedAtTheDeadline`: a 100-byte frame, a byte every 100 ms, message timeout
  600 ms: no Close frame within 10 s before the fix.
- **Cause**: `startMessageClock` ran in `handleData`, after `readFrame` returned; nothing bounded the time between a
  data frame's header and the end of its payload but each read.
- **Fix**: `MessageBudget` runs a callback once a data frame's header passed the size check; when no message is partly
  received, the connection arms the message deadline there. After the frame is read, the deadline stays the
  message's when the frame starts a message to assemble, so a message is still bounded from its first fragment, now
  from that fragment's header; otherwise it ends before the frame is dispatched, and the handler's time is not
  counted. With a message timeout, the payload of a data frame is read from the channel that is not bounded per
  read, as the wait for a message's next fragment already is: the per-read bound, also `readTimeout`, raced the
  deadline and cut the connection before its Close frame went out, so a frame whose payload stops now ends the
  session with 1008, not 1006 (`WebSocketMessageLimitsTest.aFrameWhosePayloadStopsEndsTheSessionAfterReadTimeout`).
  A message timeout of zero still means no bound but each read. A bound on the bytes all sessions hold in partial
  frames is not added (as in BUG-20261219-16).
## BUG-20270101-107 — `Filter.gzip()` created one native deflater per response in flight, with no bound

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-h2-response-body-open)
- **Module**: `chappe-api` (`GzipBody`), `chappe-http` (`Http2Connection.sendBody`)
- **Symptom**: each gzipped response built a `GzipInputStream`, whose deflater holds about 256 KiB of native memory,
  when the transport opened its body, before the send window was reserved; over HTTP/2 a client that announced
  `SETTINGS_INITIAL_WINDOW_SIZE` 0 or opened its windows a few bytes at a time kept 100 deflaters per connection alive
  for the price of 100 HEADERS frames, and nothing counted them.
- **Minimal repro**: `Http2ResponseBodyOpenTest.aBodyIsNotOpenedWhileTheStreamWindowIsClosed` (nothing is opened
  while the window is closed), `GzipBodyTest.aStreamPastTheDeflatersTheProcessMayHoldWaitsForOneToClose`.
- **Cause**: see BUG-20270101-106 (the body opened first), and no bound on the open gzip streams.
- **Fix**: the body of a stream is no longer opened before its window is (BUG-20270101-106), and the process holds at
  most 512 open gzip streams (`GzipBody.MAX_DEFLATERS`): a stream past them waits, holding nothing, for one to close. A
  response could not be sent uncompressed instead: its headers say `Content-Encoding: gzip` before its body opens.
  Reference page updated.

## BUG-20270101-106 — HTTP/2: a response body was opened before its stream had a send window, and a connection could hold a file descriptor per stream

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-h2-response-body-open)
- **Module**: `chappe-http` (`Http2Connection.sendBody`)
- **Symptom**: `sendBody` opened the body of a response (for `Body.ofFile`, a `FileInputStream`) before any flow-control
  window was reserved, and kept it open while the stream waited up to `writeTimeout` for a window. A client that
  announced `SETTINGS_INITIAL_WINDOW_SIZE` 0, or opened its windows a few bytes at a time, held a descriptor per
  stream: 100 per connection, where HTTP/1.1 holds one, while the documentation sized the descriptors against
  `maxConnections` alone.
- **Minimal repro**: `Http2ResponseBodyOpenTest.aBodyIsNotOpenedWhileTheStreamWindowIsClosed` and
  `aFewFilesAreOpenAtOnceWhateverTheNumberOfStreamsThatSendOne`.
- **Cause**: the body was opened at the top of `sendBody`, then each chunk waited for the windows.
- **Fix**: `sendBody` waits until both windows of the stream hold what its first frame needs before it opens the body
  (`awaitOpenSendWindow`, no reservation), and a file body takes one of the 16 permits of its connection while it is
  open (`MAX_OPEN_FILE_BODIES`); the streams past them wait, holding nothing. Reference page updated.
- **Not fixed**: a stream given a little window at a time still keeps its file open between two writes, up to the 16 of
  its connection; a budget per client address and per server, or a body that reopens its file at its position after a
  wait, would close that. The number of permits is a choice of this fix.
## BUG-20270101-101 — HTTP/1.1: a request body was bounded per read only, so a byte just under `readTimeout` held the connection for ever

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-http1-body-progress)
- **Module**: `chappe-http` (`TimedReadChannel`, `HttpConnection`)
- **Symptom**: the socket reads of an HTTP/1.1 request body each got the whole `readTimeout` (30 s by default) again, so
  a client that sent one byte of a `Content-Length` or chunked body just under the timeout, again and again, held its
  connection and the handler reading the body for as long as it liked, up to the 1,000 connections of its address. The
  request head, each chunk framing element and the body of an HTTP/2 stream were bounded as a whole.
- **Minimal repro**: `TimedReadChannelProgressTest.aBodyThatTricklesAByteWithinEachReadTimeoutIsCutOnceTheTimeoutIsSpent`,
  `RequestBodyReadTimeoutTest.aBodyDrippedAByteAtATimeIsCutAtTheReadTimeoutInAll`,
  `Http1BodyWaitBoundsTest.aFixedLengthUploadDrippedAByteAtATimeIsCut`.
- **Cause**: the body channel was a `TimedReadChannel` in `EACH_READ` mode: each read was armed with the whole timeout.
- **Fix**: a body channel in a new `MAKING_PROGRESS` mode, restarted for each request body: the reads may wait
  `readTimeout` in all while the body brings fewer than 1 KiB, and each 1 KiB received gives them the whole timeout
  again, as for an HTTP/2 stream (BUG-20261210-83). Each read is armed with what is left of the wait.
- **Behaviour change**: a body sent in pieces of less than 1 KiB, slower than 1 KiB per `readTimeout`, is cut; a slow
  upload that keeps sending 1 KiB within each `readTimeout` is not. `RequestBodyReadTimeoutTest` and
  `Http1BodyWaitBoundsTest` sent a byte per gap: they send 1 KiB now. Reference, configuration and `ServerConfig`
  Javadoc updated.
## BUG-20270101-114 — HTTP/2: a cancelled stream kept its unread request body queued, and went on queueing what the peer sent

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-h2-cancelled-stream-body)
- **Module**: `chappe-http` (`Http2Stream.cancel`, `offerData`, `Http2BodyInputStream`)
- **Symptom**: (1) `cancel()` (the peer's `RST_STREAM`, an error the peer provoked, the end of the connection) gave the
  connection receive window back for the request body bytes still unread, but left them in the stream's queue; the
  handler of a reset stream is neither interrupted nor ended, so while it ran on without reading, the queue stayed
  reachable and the peer could refill the connection window again and again: up to 100 running handlers each held a
  full stream window of dead body, against the documented bound (a connection never holds more unread body bytes than
  its window). (2) A stream cancelled for its gRPC deadline (`expire()`) stays in the connection's map until its handler
  returns: `offerData` went on queueing what the client sent, counting none of it, and `handleData` credited every frame
  back, so only the stream window bounded each queue.
- **Minimal repro**: `Http2StreamConnectionCreditTest.aCancelDropsTheBodyQueuedAndUnread` and
  `bytesQueuedAfterACancelAreDroppedAndHoldNoRoom`.
- **Cause**: `cancelKeepingResponseBody` released the unread count and woke the reader but never cleared `dataQueue`
  (only `rejectBody()` did), and `offerData` had no check of the cancelled state.
- **Fix**: a cancel drops the queued body under the queue lock, and a cancelled stream queues nothing more (the caller
  gives the frame's room back at once, as before). The body is then cut: its reader fails, even when END_STREAM was
  received (`Http2Stream.isBodyDropped`), never reads a truncated body as a whole one. What the reader already took is
  still readable.
- **Behaviour change**: `bytesQueuedAfterTheEndHoldNoRoom` asserted that a body offered to a cancelled stream could
  still be read; it now asserts that the read fails.
## BUG-20270101-102 — HTTP/2: the floor of a DATA frame on the connection window followed the peer's initial window size

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-h2-connection-send-floor)
- **Module**: `chappe-http` (`Http2Connection.sendFloor`, `tryReserveSendWindow`, `awaitConnectionWindow`)
- **Symptom**: a peer that announced `SETTINGS_INITIAL_WINDOW_SIZE` 0 or 1, opened each stream window once with one
  `WINDOW_UPDATE`, and credited the connection window a byte at a time, made the server wake every sender parked on
  the connection window and write and flush a DATA frame of one byte per credit, none of it counted against the
  budget of frames that serve no request. The guard of BUG-20261219-42 (a frame waits for 1 KiB of the connection
  window) only held for a peer that announced a large initial window.
- **Minimal repro**: `Http2ControlFrameFloodTest.aConnectionWindowOpenedAByteAtATimeMakesNoOneByteFramesWhateverTheInitialWindow`.
- **Cause**: the floor (`min(remaining, 1 KiB, half the peer's initial window)`) served both windows, but that
  setting governs the windows of the streams and not the connection window: the comment that a peer then needs one
  `WINDOW_UPDATE` per frame held for the stream window only.
- **Fix**: the connection window has a floor of its own, `min(remaining, 1 KiB)`, that does not follow the settings
  any more (the wait no longer re-registers its floor when `SETTINGS_INITIAL_WINDOW_SIZE` changes); the stream window
  keeps the reduced floor, which lets a reader that opens its window a byte at a time be served. Reference page updated.
- **Behaviour change**: `aSenderParkedOnTheConnectionWindowFollowsALowerInitialWindow` asserted the old behaviour (a
  sender went on with 500 bytes of connection window after the peer lowered its initial window to 1,000): it now
  asserts that 1 KiB is still needed.
## BUG-20270101-105 — gRPC-Web over HTTP/1.1: a failed body read escaped the producer thread and the call ended as an empty 200

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-grpc-web-http1-call)
- **Module**: `chappe-grpc` (`GrpcRoute.runGrpcWebBuffered`)
- **Symptom**: the body of a gRPC-Web request over HTTP/1.1 is read in the constructor of `GrpcWebBufferedCall`, on the
  virtual thread of `OutputStreamBody`. An `IOException` there (a `Content-Length` body cut short, bad chunk framing, a
  chunked body past `maxRequestSize`, a read timeout) was rethrown as `UncheckedIOException` outside the guarded block,
  reached the thread's uncaught-exception handler (a stack trace on `System.err` by default), and the response, already
  started, ended cleanly and empty.
- **Minimal repro**: `GrpcWebHttp1CallTest.aBodyCutShortEndsTheCallWithoutAnUncaughtException`.
- **Cause**: the constructor ran before the `try` that sends handler failures to the rationed log.
- **Fix**: a failed body read is logged at `DEBUG`, without the request's bytes, and the producer ends without
  rethrowing: the connection closes after a failed body read anyway.
- **Not done**: making `OutputStreamBody`'s producer catch any `RuntimeException` and fail the pipe, so that a response
  is cut short rather than ended cleanly: a piped stream cannot be failed from its writer end.

## BUG-20270101-104 — gRPC-Web over HTTP/1.1: a call had no deadline watchdog and no cancel signal

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-grpc-web-http1-call), for the deadline; OPEN for the client that leaves and the idle call
- **Module**: `chappe-grpc` (`GrpcRoute.runGrpcWebBuffered`, `GrpcWebBufferedCall`)
- **Symptom**: a gRPC-Web request over HTTP/1.1 reached the handler on the thread that produces the response body with
  none of the bounds of the HTTP/2 path: `grpc-timeout` only fed `deadline()`, `isCancelled()` was `false`, and the
  connection thread blocked on the pipe and never read the socket. A handler that waits without sending (a watch or
  subscribe style server-streaming handler, or a loop on `isCancelled()` or `deadline()`) held its call, and the
  connection, for as long as it liked, against `GrpcCall`'s Javadoc.
- **Minimal repro**: `GrpcWebHttp1CallTest.aHandlerThatWaitsWithoutSendingIsCancelledAtTheDeadlineOfTheCall`.
- **Cause**: `GrpcWebBufferedCall` was a single-threaded object with no watchdog.
- **Fix**: a watchdog virtual thread, started when the request has a `grpc-timeout`, ends the call at it: the call is
  cancelled (`isCancelled()` is `true`), completes `DEADLINE_EXCEEDED` unless the handler completed it, and its response
  body is closed, so the client has its status at the deadline and not when the handler returns. `send`, `complete`,
  `addTrailer` and `isCompleted` are synchronized for it.
- **Not fixed**: a call with no `grpc-timeout` is still unbounded, and `isCancelled()` does not say that the client
  left: the disconnect probe of the HTTP/1.1 connection is armed for the handler's run, not for the body producer
  thread the call runs on, and an idle timeout for a streamed HTTP/1.1 response needs the transport. Left to the
  maintainer.
## BUG-20270101-108 — gRPC-Web client: the length of a frame was read as a signed int, and a malformed body threw an unchecked exception

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-grpc-web-client-frame-length)
- **Module**: `chappe-grpc-client` (`GrpcWebClient.parseBody`)
- **Symptom**: a response body whose frame declared a length with the top bit set (`00 FF FF FF FF`), or a length that
  overflowed `i + 5 + len`, made `Arrays.copyOfRange` throw `IllegalArgumentException`, and a truncated frame threw
  `IllegalStateException`: both left `unary()` and `serverStream()`, which declare `IOException` and
  `InterruptedException` only, and the reference page says a malformed body fails with an `IOException`.
- **Minimal repro**: `GrpcWebClientBodyTest.aBodyThatIsNotASequenceOfFramesFailsWithAnIoException` (five bodies).
- **Cause**: the four length bytes were assembled into a signed `int`, and the bound check added to it in `int`
  arithmetic; the other three length-prefix parsers of the project read an unsigned long.
- **Fix**: the length is an unsigned `long`, checked against what is left of the body (`len > body.length - i - 5`)
  before anything is copied, and a truncated prefix or payload is an `IOException`.
## BUG-20270101-109 — The accept loop ended for good on an `Error` while the server stayed marked as running

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-accept-loop-error)
- **Module**: `chappe-core` (`AcceptLoop.run`, `AcceptLoop.dispatch`, `ChappeServer.dispatch`)
- **Symptom**: `AcceptLoop` handled an `IOException` or `RuntimeException` of `accept()` and a `RuntimeException` of the
  dispatcher, and the class comment said "An Error still ends the loop": an `OutOfMemoryError` on the accept thread
  (a full heap: each TLS connection allocates buffers and an engine before any client byte) ended the virtual thread
  `chappe-accept`. Nothing restarted it, cleared `running` or closed the listener, so the kernel kept completing
  handshakes into the backlog and nobody accepted them; the accepted channel of the failing iteration stayed open and
  registered.
- **Minimal repro**: `AcceptLoopTest.aDispatcherThatThrowsAnErrorDropsTheSocketAndTheLoopGoesOnAfterAPause`: the loop
  returned after the error, the next connection was never accepted.
- **Cause**: no handler for `Error` in `run()`, in `dispatch` of the loop or in `ChappeServer.dispatch`.
- **Fix**: an `Error` after a connection was accepted closes it (its slot goes back) and reaches `run()`, which handles it
  as a failed `accept()`: a `WARNING` (rationed as the failed accepts are), a pause that grows to 1 s, and the loop goes
  on. `ChappeServer.dispatch` deregisters and closes the channel for an `Error` as for a `RuntimeException`. The loop
  never stops for an error: a server that cannot accept stays visible by its log and is supervised as before.
- **Not done**: allocating the TLS buffers only once the first bytes of a ClientHello have arrived.
## BUG-20270101-111 — Access log: the Javadoc promised that a direct client cannot forge its IP, which is false for a private peer

- **Date**: 2027-01-01
- **Status**: DOCUMENTED (fix/chappe-access-log-trust); the default stays as documented, see below
- **Module**: `chappe-api` (`Filter.accessLog`), docs
- **Symptom**: `Filter.accessLog()` and `accessLog(sink)`, with no CIDR list, trust `X-Forwarded-For`, `X-Real-IP`,
  `X-Forwarded-User` and `Gap-Auth` from every loopback, any-local, site-local and link-local peer, as the reference
  page documents. The Javadoc said a client talking to chappe directly cannot forge its IP with those headers, which
  the code contradicts for a client whose own socket address is private (an intranet, a container network, a NAT or L4
  balancer that rewrites the source address); `chappe serve` has no setting for the trusted proxies. The fields are
  used for logging only, and escaped: no line is forged.
- **Minimal repro**: none needed: the behaviour is the documented one (`AccessLogTrustedProxyTest`), the claim is wrong.
- **Fix**: the Javadoc and the reference page now say who can choose the logged address and user. The default is not
  changed: trusting no forwarding header without a CIDR list breaks a documented behaviour and every deployment behind
  a private-network reverse proxy. A setting for `chappe serve` is left to the maintainer.

## BUG-20270101-112 — Router: the routing key kept the escapes of sub-delimiters and the case of the others, which a Servlet container does not

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-routing-key-sub-delims)
- **Module**: `chappe-api` (`PathNormalization.routingKey`)
- **Symptom**: the routing key decoded the escapes of `ALPHA DIGIT - . _ ~` only and kept every other escape as it was
  sent, in the case it was sent. A mount or group prefix that holds a sub-delimiter (`/admin@x`) or a percent-encoded
  non-ASCII character (`/caf%C3%A9`) therefore had spellings the router did not match (`/admin%40x`,
  `/caf%c3%a9`), while Foy decodes every escape but `%2F`, `%5C`, `%00` and controls and maps both spellings to the
  same servlet: a filter on the group did not run for them.
- **Minimal repro**: `PathNormalizationTest.theRoutingKeyReadsThePathAsAServletContainerDoes` (`/admin%40x`,
  `/caf%c3%a9`).
- **Cause**: the key was decoded for the unreserved characters only (RFC 3986 §6.2.2.2), and not normalized for the
  case of hexadecimal digits (§6.2.2.1).
- **Fix**: the escapes of `! $ & ' ( ) * + , = : @` are decoded too (not `%3B`, which a later decoding would take
  for a path parameter), and the digits of every escape the key keeps are in upper case. `%2F`, `%5C`, `%00` and the
  controls stay escapes.
- **Behaviour change**: `/caf%c3%a9` now matches a route `/caf%C3%A9` (the reference page said it did not), a route
  registered with lower-case digits matches no request, and handlers see the decoded sub-delimiters in `path()`.
  Reference page updated.
## BUG-20270101-113 — Router: its own 404 and 405 answers passed outside every filter

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-router-own-answers-filtered), for the 404 and the 405; the 400 stays outside, as documented
- **Module**: `chappe-api` (`DefaultRouterBuilder.CompiledRouter`)
- **Symptom**: the path no route and no mount matched (the `notFound` handler, 404 by default) and the method a route does
  not have (405) were answered without `Scope.wrap`: no filter added with `Router.Builder.filter` ran for them. An access
  log filter wrote no line, header filters added nothing, and a guard on the root builder did not run before a
  `notFound` handler the application set, while the documentation of the runtime recipe
  (`router("default").filter(Filter.accessLog())`) says the filters see the 404 requests.
- **Minimal repro**: `RouterOwnAnswersFilterTest` (`theAnswerForAPathNoRouteMatchesPassesThroughTheRootFilters`,
  `theAnswerForAMethodARouteDoesNotHavePassesThroughTheRootFilters`, `theNotFoundHandlerRunsBehindTheRootFilters`).
- **Cause**: the router called `fallback.handle` and `methodNotAllowed(...)` directly.
- **Fix**: both run behind the filters of the root builder, in the order they were added. The `400` to a path that does not
  resolve within the root keeps answering before any filter runs: it is documented and tested (BUG-20261219-43), and the
  request it refuses is not a request a filter could route.
## BUG-20270101-103 — gRPC: a message being received, and a gRPC-Web text body, were bounded by no shared budget, and a partly received message by no progress deadline

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-grpc-message-bounds), stacked on fix/chappe-grpc-inflate-budget (BUG-20270101-100)
- **Module**: `chappe-grpc` (`GrpcFrameReader`, `GrpcReceiveGuard`, `GrpcWebCallImpl`, `GrpcInflateBudget`), `chappe-http`
  (`Http2Stream.boundMessageRead`)
- **Symptom**: (1) the payload of a message (up to 4 MiB) was copied onto the heap as it arrived, and credited back to
  the flow-control windows as it was read, so the windows did not bound it, and the inflate budgets counted gzip
  messages only: the 100 streams of a connection held up to 400 MiB, the connections of an address and of the server
  more. (2) The read of the payload of a message had no deadline but `streamIdleTimeout` (5 minutes), restarted by each
  DATA frame of one byte, where a plain request body must bring 1 KiB per `readTimeout`. (3) A gRPC-Web text call over
  HTTP/2 read its whole body (up to `maxRequestSize`, 10 MiB) into an array in the constructor of the call, 100
  streams at a time, with no shared bound.
- **Minimal repro**: `GrpcMessageBoundsTest` (`aMessageThatDoesNotFitInWhatIsLeftEndsTheCallWithResourceExhausted`,
  `aMessageWhoseBytesStopArrivingEndsTheCallAfterTheReadTimeout`, `aTextBodyPastWhatIsLeftEndsTheCallBeforeTheHandlerRuns`).
- **Cause**: `GrpcFrameReader.readFrame` read the payload with `readNBytes` under no guard, and the text body was read
  with `readAllBytes`.
- **Fix**: a payload guard around the read of each payload (`GrpcReceiveGuard`): the declared length is charged to the
  inflate budget of the connection and, for the share of the client address, of the server (`reserveReceived`), a
  message that does not fit ends its call with `RESOURCE_EXHAUSTED`; and the reads of the payload are bounded by
  `readTimeout` as a whole while they bring fewer than 1 KiB (`Http2Stream.boundMessageRead`), ending the call
  `UNAVAILABLE` as an idle stream does. The wait between two messages keeps `streamIdleTimeout` alone. The text body is
  read in chunks charged to the same budgets, held until the call ends, refused before the handler runs.
- **Behaviour change**: a call that has more than the connection's 32 MiB (or the address's 64 MiB, the server's 256
  MiB) of messages being received at once, or a text body of which the same is true, gets `RESOURCE_EXHAUSTED`; the
  budgets are documented in the reference and configuration pages.

## BUG-20270101-100 — gRPC: one client address could use up the server's gzip inflate budget, and small messages were granted past it

- **Date**: 2027-01-01
- **Status**: FIXED (fix/chappe-grpc-inflate-budget)
- **Module**: `chappe-grpc` (`GrpcServerInflateBudget`, `GrpcInflateBudget`, `GrpcCallImpl`, `GrpcWebCallImpl`)
- **Symptom**: (1) the calls of one client address, on a few connections of 32 MiB each (eight fill the 256 MiB of the
  server), could hold the whole server-wide inflate budget: every gzip message of every other client past 64 KiB was
  then refused with `RESOURCE_EXHAUSTED`. (2) The 64 KiB that a message is granted whatever the room left was granted
  by both budgets even when nothing was left, and nothing counted the calls holding such a message: the excess was
  64 KiB per concurrent call, about 6.4 MiB per connection at 100 streams, times the connections, contrary to what the
  Javadoc and the reference page said (the heap the inflation pins is bounded whatever the number of connections).
  The status message also told the client how many bytes the server had left.
- **Minimal repro**: `GrpcServerInflateBudgetTest.oneClientAddressCannotHoldMoreThanAQuarterOfTheServerBudget`,
  `aSmallMessageIsRefusedOnceTheServerHasNoRoomForIt`, `manySmallMessagesNeverHoldMoreThanTheServerBudget`,
  `theRefusalsForTheServerBudgetCarryNoCountOfTheRoomLeft`.
- **Cause**: the server budget was one counter with no share per client, and both `reserve` methods clamped the grant
  up to the small-message floor instead of to the room.
- **Fix**: the budget of a connection knows the key of its client address (IPv4 address, IPv6 /64, as for the
  connection limits), and the server budget keeps a counter per address: an address may hold a quarter of the budget
  (64 MiB by default); a message past what is left of that share ends its call with `RESOURCE_EXHAUSTED`. The floor
  is no longer granted past the room: what the server and the share of the address have left bounds every grant,
  small messages included, so what the calls hold never exceeds the server budget. The status message names the
  budget that refused the message and no count of bytes. Javadoc, `reference.adoc`, `configuration.adoc` and the
  module page updated.

## BUG-20270101-20 — the 1.0.0-RC1 release build could not resolve `chappe-test-support` for `chappe-grpc`

- **Date**: 2027-01-01
- **Status**: FIXED (fix/release-test-deps-of-published)
- **Module**: `chappe-grpc` (its pom), `.forgejo/scripts/check-unpublished-dependencies.py`
- **Symptom**: the dry run of the 1.0.0-RC1 release (Release workflow, run 12348, on `ffee25c8cc`) stopped at the
  ninth project: `Could not resolve dependencies for project io.vidocq.transport.chappe:chappe-grpc:jar:1.0.0-RC1 —
  io.vidocq.transport.chappe:chappe-test-support:jar:1.0.0-RC1 (test) … Could not find artifact … in central`.
- **Minimal repro**: `python3 .forgejo/scripts/check-unpublished-dependencies.py` at `ffee25c8cc` reports
  `chappe-grpc depends on chappe-test-support, which release.sh leaves out of a release`.
- **Cause**: `chappe-test-support` (#685, 2026-12-21) keeps `maven.deploy.skip=true`, so release.sh builds the
  release with `-pl !:chappe-test-support`, and `chappe-grpc`, which is released, depended on it at test scope:
  `-DskipTests` still resolves the test scope, and no release of the fixtures exists. A SNAPSHOT build hid it, since
  the fixtures' SNAPSHOT is deployed (vidocq#724). 0.5.0 came before #685.
- **Fix**: `chappe-grpc` compiles the sources of `chappe-test-support` as test sources of its own
  (build-helper-maven-plugin `add-test-source`), as `chappe-http` does; in its test run the fixtures belong to
  `io.vidocq.transport.chappe.grpc`, which `chappe-http` already exports its HTTP/2 packages to, so the
  `--add-exports … =ALL-UNNAMED` options go. The check of `pr.yml` now also fails on a released project that depends,
  at any scope, on a project release.sh leaves out (`check-unpublished-dependencies-test.py`). `chappe-grpc`: 77 tests,
  0 failures.

## BUG-20270101-21 — `RawHttpTest.aResponseThatEndsIsReturnedWhole` failed once with a connection reset

- **Date**: 2027-01-01
- **Status**: OPEN (not reproduced)
- **Module**: `chappe-conformance` (the test), possibly `chappe-http`
- **Symptom**: in a full local build with tests (`mvn clean && ./fastbuild.sh --tests`, parallel `-T 1C`, the
  maintainer's Mac, 2026-12-31 around 22:55 local time), `RawHttpTest.aResponseThatEndsIsReturnedWhole` failed with
  `RuntimeException: Failed to read response`, caused by `java.net.SocketException: Connection reset` in
  `RawHttp.readAll`. The next full build passed.
- **Minimal repro**: none yet.
- **Cause hypothesis**: the test's `Peer` accepts, writes its answer and closes without reading the request the client
  sent; closing a socket with unread input sends a RST, which can reach the client before it read the whole answer.
  Not proven.
- **Investigations**:
  - 2026-12-31: three local probes, none reproduced it: the peer waiting 200 ms before it closes (3/3 green); the
    client waiting 200 ms before it writes (3/3 green); 4 000 concurrent exchanges, which gave 52 one-second read
    timeouts under load and no `Connection reset`. No code changed; a second occurrence will be compared with this one.

## BUG-20261226-92 — disarming the disconnect probe held the connection for up to 100 ms

- **Date**: 2026-12-26
- **Symptom**: under Vidocq on a Mac, `GET` of a servlet forwarding to a JSP page at 5 000 req/s had a p99 of 83 ms (2 ms at the median, 4 ms on a plain servlet). The connection read no next request until the probe of the previous one woke up.
- **Repro**: `DisconnectProbeWakeTest#disarmingAWaitingProbeDoesNotWaitOutItsPeriod`: with a probe period of hours, the next request of the connection is never answered.
- **Cause**: `probeLoop` waited its 100 ms in `Thread.sleep`, which only an interrupt ends, and `disarmDisconnectProbe` set the flag and joined. The probe is armed when a release of the response body waits for its producer (`ExchangeHold` of Foy), a race that about 1.5 % of the requests lost on the Mac and about 0.01 % on the Linux bench host, under the p99 there.
- **Fix**: the probe parks, and the disarm unparks it; the probe reads its armed state again after every wake-up. No interrupt: one landing in the channel read would close the connection.
- **Measured**: BENCH-20261226-04 of `Vidocq/vidocq-benchmarks`.
- **Status**: FIXED (chappe-disconnect-probe-wake).

## BUG-20261225-61 — `writeTimeout` did not apply to the writes of an upgraded connection

- **Date**: 2026-12-25
- **Status**: FIXED (test/chappe-chaos)
- **Module**: `chappe-http`
- **Symptom**: a write of `UpgradedConnection.output()` did not respect `writeTimeout`, unlike the writes of a
  response or of a WebSocket session. Over plaintext and TLS alike.
- **Minimal repro**: `UpgradeWriteTimeoutTest` (chappe-tests).
- **Cause**: `HttpConnection.runUpgrade` handed `UpgradedConnectionImpl` the raw write channel.
- **Fix**: the upgraded output writes through `TimedWriteChannel`, and a write that passes the deadline also closes
  the `UpgradedConnection`, so the connection thread stops waiting for an application that does not call `close()`.
  An upgraded connection that writes nothing is not timed.

---

## BUG-20261223-08 — `Http2RequestFlowControlTest.theBytesNobodyReadGoBackWhenTheStreamsEnd` fails now and then

- **Date**: 2026-12-23
- **Status**: FIXED (fix/chappe-h2-credit-test-race): the test, not the server
- **Module**: `chappe-tests`
- **Symptom**: once in about 10 full runs of `chappe-tests`, while other builds loaded the machine:
  `credited 32768 ==> expected: <true> but was: <false>` at the `assertTrue` that follows `h2.await(TYPE_WINDOW_UPDATE, 0)`.
  Six runs of the class alone, on an idle machine, were green.
- **Minimal repro**: `./mvnw -pl vidocq-components/vidocq-components-transport/chappe/chappe-tests verify
  -Dtest=Http2RequestFlowControlTest` in a loop, with the CPU loaded.
- **Cause (hypothesis, not checked)**: the test reads the first connection-level `WINDOW_UPDATE` and expects it to give
  back the 3 x 65,535 bytes of the three unread bodies. The three handlers are released together and their streams end
  one after the other, so the first update may carry only what was given back so far (32,768 here), the others
  following in later frames. The assertion would then have to add up the updates until 65,535 has come back.
- **Not fixed here**: it came up during a Sonar clean-up that does not touch this test.
- **Investigations**:
  - 2026-12-25: failed in the `producer` job of #1409 (no Chappe server change). Cause checked, and it is not the one
    guessed above. The test released the handlers right after its flush, before the server had handled every DATA
    frame. A stream whose handler ends gives back the unread bytes it holds (`Http2Stream.releaseUnreadBytes`): when
    stream 1 ended after two of its four frames, it gave back 32,768 bytes, at or above the update threshold of the
    256 KiB window (32,767), so that was the first `WINDOW_UPDATE`; its last two frames, arriving for a stream that was
    gone, were credited after it. Reproduced every time by a throwaway test that ends stream 1 after two frames:
    `credited 32768`, the message of the CI runs. The server is right.
  - Fix: the test sends a PING and reads up to its ACK before it releases the handlers (`awaitPingAck`). The server
    handles frames in order, so every DATA frame is counted before a stream ends, and each end gives back its 65,535
    bytes at once. Green 16 runs out of 16, the class 13/13, `spotless:check` clean.

---

## BUG-20261221-26 — The Docker images of `chappe-bench` no longer build since the protocol modules

- **Date**: 2026-12-21
- **Status**: FIXED on `chore/chappe-protocol-modules-cleanup`
- **Module**: `chappe-bench` (`docker/Dockerfile`, `docker/shootout/Dockerfile.jvm`, `docker/shootout/Dockerfile.chappe-native`)
- **Symptom**: `docker build -f chappe-bench/docker/Dockerfile .` from the Chappe folder (and `run-remote.sh`, and the
  `jvm` and `chappe-native` services of the shootout compose file) stops at the first Maven step with
  `Child module .../chappe-websocket of .../pom.xml does not exist`, for each module added by #685.
- **Minimal repro**: copy the files the old Dockerfile copies (the POMs of 8 modules, the `src` of 4) to a new
  directory and run `./mvnw -pl chappe-bench -am -DskipTests package` there.
- **Cause**: the Dockerfiles copy the POMs module by module, and the reactor POM lists `chappe-test-support`,
  `chappe-websocket`, `chappe-grpc`, `chappe-files` and `chappe-grpc-client`, whose folders were not in the image.
  Besides, the tests of `chappe-http` compile the sources of `chappe-test-support` as test sources, so the build needs
  its `src` even with `-DskipTests`. A second, older defect: the default entry point of `Dockerfile` named
  `fr.vidocq.chappe.bench.OptimizationsRunner`, a package that no longer exists.
- **Fix**: the three Dockerfiles copy the POM of every module the reactor lists, and the `src` of `chappe-api`,
  `chappe-http`, `chappe-core`, `chappe-bench` and `chappe-test-support`; the entry point is
  `io.vidocq.chappe.bench.OptimizationsRunner`. Checked without Docker (no access to the daemon here): the files
  each Dockerfile copies, put in a new directory, build `chappe-bench` and copy its runtime dependencies; the old
  Dockerfile fails there as above.

---

## BUG-20261221-51 — gRPC client test: the fake server lost interleaved requests, so the calls "never reached" it

- **Date**: 2026-12-21
- **Status**: FIXED on `fix/chappe-grpc-cancel-reset-flake` (test code only)
- **Id**: this id extends the 41–50 range reserved for the fixes of the same day; it was free.
- **Module**: `chappe-grpc-client` (tests: `FakeH2Server`)
- **Runner**: Codefloe CI, `pr-validate` producer job (Vidocq/vidocq#1237, commit 81fb0bbe, around 03:05 UTC);
  intermittently on other branches before.
- **Symptom**: `GrpcClientCancelResetTest.a_reset_that_cannot_be_written_in_time_closes_the_connection_and_ends_the_other_calls`
  failed after 10.01 s at line 123, `the calls never reached the server ==> expected: <true> but was: <false>`. The
  same code passed before and after.
- **Minimal repro**: run the test 60 times in a row (`@RepeatedTest(60)`) on a laptop with no extra load: 4 failures,
  all at line 123. Starting three calls on one connection and reading them with `FakeH2Server.Conn.request()`, 200
  times: 12 failures, each with the server's script ending on `IOException: expected DATA, got HeadersFrame`. With
  as many busy virtual threads as cores, both versions passed 200 times out of 200: fewer free carriers make the
  sending threads run one after another, so the frames interleave less.
- **Cause**: in the test server, not in the client or the server. The client sends the HEADERS of a call under the
  connection's HEADERS lock and its DATA after releasing it, so the HEADERS of another call may go out between the
  HEADERS and the DATA of the first one. HTTP/2 allows this. `FakeH2Server.Conn.request()` read one request at a
  time and expected the DATA of that stream right after its HEADERS. On any other frame it threw, the test's
  server script took the exception for the end of the connection, and its latch never reached three. The test then
  waited out its 10 s safety net.
- **Fix**: `request()` assembles each stream on its own (HEADERS, then its DATA, with the frames of other streams in
  between) and returns the next request to end. A stream reset before its request ended is dropped. The test waits
  on the same latch as before, which the server counts down as each whole request arrives. After the fix: 0 failures
  in 200 runs of the three-call repro and in 60 runs of the test. What the test proves is unchanged.

## BUG-20261221-43 — Trust material with `tls.client-auth=none` was accepted without a word

- **Date**: 2026-12-21
- **Status**: FIXED on `fix/chappe-listener-hardening`
- **Module**: `chappe-api` (`TlsMaterial`)
- **Symptom**: `vidocq.tls.trust-cert` or `vidocq.tls.trust-store` set while `vidocq.tls.client-auth` stays `none`
  (its default) started a listener that asks no client for a certificate: the trust material was read and unused, and
  nothing said so. An operator who set the trust key alone could believe client certificates were required. The
  opposite case, `client-auth` without trust material, already stops the start.
- **Minimal repro**: `TlsTrustWithoutClientAuthLogTest.aTrustCertWithoutClientAuthIsAcceptedWithAWarningNamingBothKeys`:
  no WARNING was logged.
- **Cause**: `TlsMaterial.context` checked only the direction that needs trust material.
- **Fix**: a WARNING at start, on the logger `io.vidocq.chappe.api.settings.TlsMaterial`, names the trust key set
  and `client-auth`, for the `https` listener and for a listener with TLS of its own. The start is not refused, and
  nothing else changes. Documented in HTTPS, "client-auth: request or required?".

## BUG-20261221-42 — Without `default` in `listeners`, the HTTPS listener bound every address whatever `http.host` said

- **Date**: 2026-12-21
- **Status**: FIXED on `fix/chappe-listener-hardening`
- **Module**: `chappe-api` (`ServerSettings`), `vidocq-runtime-chappe-webserver-extension` (`ChappeServerBootstrap`)
- **Symptom**: with `vidocq.chappe.listeners=internal` (a list without `default`), `vidocq.http.host=127.0.0.1`,
  the TLS key material set and `vidocq.https.host` unset, the `https` listener bound `0.0.0.0:8443` and served every
  mount of `default` to the network, while the operator had restricted the host to the loopback. Its start-up line
  read `https://localhost:8443/`, which hid it.
- **Minimal repro**: `TlsConfigurationTest.withoutTheDefaultListenerTheHttpsListenerStillBindsTheHttpHost`: the
  host was `0.0.0.0`; `ChappeServerHttpsTest.withoutTheDefaultListenerTheHttpsListenerBindsTheHttpHost` in the
  runtime.
- **Cause**: `ServerSettings` took the host the HTTPS listener inherits from the placed `default` listener only, and
  fell back to every address when the list did not name it; `http.host` was read nowhere else.
- **Fix**: the inherited host is that of `default` (`listener.default.host` or its alias `http.host`), read whether
  the list names it or not; `https.host` still wins. The start-up line of a listener bound to every address adds the
  address it bound: `started on https://localhost:8443/ (bound to every address, 0.0.0.0:8443)`. Documented in
  HTTPS (`vidocq.https.host`) and Configuration, "Several listeners".

## BUG-20261221-41 — HTTP/2 over plain HTTP (h2c with prior knowledge) could not be turned off

- **Date**: 2026-12-21
- **Status**: FIXED on `fix/chappe-listener-hardening`
- **Module**: `chappe-api` (`Server.Builder`, `ServerSettings`), `chappe-core` (`ChappeServer`,
  `ChappeServerBuilder`), `vidocq-runtime-chappe-webserver-extension`
- **Symptom**: every plain HTTP listener handed a connection whose first six bytes are `PRI * ` to the HTTP/2
  implementation (frame reader, HPACK decoder, streams), before any request was routed. No builder option and no key
  turned that off while keeping the listener: an application whose clients all speak HTTP/1.1 over plain HTTP, or
  HTTP/2 over TLS only, still exposed the whole HTTP/2 code to any client of the network.
- **Minimal repro**: `Http2CleartextSwitchTest.http2CleartextOffClosesAConnectionThatOpensWithThePreface`: there
  was no `http2Cleartext` to call; a raw socket sending the preface and an empty `SETTINGS` got the server's
  `SETTINGS` back.
- **Cause**: `ChappeServer.handleCleartextConnection` switched to `Http2Connection` on the preface unconditionally.
- **Fix**: `Server.Builder.http2Cleartext(boolean)`, `true` by default (nothing changes by default), and the key
  `http.h2c` (`vidocq.http.h2c` in a Vidocq application), applied by `ServerSettings.applyLimits` to every listener.
  Off, a plain connection that opens with the preface is closed before anything is written; HTTP/1.1 is served as
  before, and TLS with ALPN `h2` is not affected. A value other than `true` or `false` fails the start, naming the
  key. Documented in Configuration, "HTTP/2 over plain HTTP", with a hardening note.

## BUG-20261219-20 — gRPC: the gzip inflate budget was per HTTP/2 connection only, so many connections multiplied the heap it bounds

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-grpc-inflate-server-budget`
- **Module**: `chappe-http` (`GrpcInflateBudget`, `GrpcServerInflateBudget`)
- **Symptom**: each HTTP/2 connection could hold up to its own inflate budget (32 MiB) of inflated gRPC messages at
  once, and a server accepts 1,000 connections per client address and 10,000 in all by default. A client with many
  connections, each sending `grpc-encoding: gzip` messages of a few kilobytes that inflate to 4 MiB, and its handlers
  slow to return (a response blocked on a closed send window), pinned about 32 MiB per connection: the heap grew with
  the number of connections, with nothing to stop it.
- **Minimal repro**: `GrpcServerInflateBudgetTest.connectionsWithinTheirOwnBudgetAreRefusedOncePastTheServerBudget`:
  several connection budgets, each inflating below its own limit, together past what the server may hold; none was
  refused.
- **Cause**: the budget was an object of each connection (`Http2Connection`), and nothing counted what all the
  connections held.
- **Fix**: `GrpcServerInflateBudget`, one per process, which every connection budget also draws on: the room an
  inflation may fill is reserved (atomically) before it starts, and the unused part given back, so that no two
  connections spend the same room. A message past what the server has left ends its call with `RESOURCE_EXHAUSTED`,
  as for the connection's budget, unless it inflates to 64 KiB or less. Default 256 MiB, eight connection budgets;
  system property `io.vidocq.chappe.grpc.serverInflateBudget`, in bytes, read once, like the connection's
  `io.vidocq.chappe.grpc.inflateBudget` it complements (neither is a `ServerConfig` setting).
## BUG-20261219-19 — HTTP/2: HEADERS on a reset stream, and streams opened after the GOAWAY of a stop, were not counted

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-http2-head-and-refused-streams`
- **Module**: `chappe-http` (`Http2Connection.handleHeaders`, `Http2Connection.completeHeaders`)
- **Symptom**: two kinds of HEADERS frame cost the server work, and no budget of the connection counted them. A HEADERS
  frame on a stream the server had reset (an early response that ended the stream with `RST_STREAM(NO_ERROR)`, a
  malformed request) was copied, HPACK-decoded and dropped, with a new `Http2Stream` allocated for it, and a client
  could repeat it on the same stream id for as long as the server remembered it. While the server was stopping, each
  stream a client opened after the `GOAWAY` was decoded and answered with a flushed `RST_STREAM(REFUSED_STREAM)`, with
  nothing to end the connection before the grace period did, and each earned the client one free frame of an unknown
  type.
- **Minimal repro**: `Http2UnservedStreamBudgetTest.aFloodOfHeadersOnAResetStreamEndsTheConnection` and
  `aFloodOfStreamsOpenedAfterTheStopEndsTheConnection`: 20,000 frames, and the connection was still open.
- **Cause**: `handleHeaders` returned from the reset-stream branch, and `completeHeaders` from the refusal at stop,
  without `countControlFrame()`, which every other refusal calls.
- **Fix**: both count one frame of the budget of frames that serve no request (`PeerBudget`, 1,000 in a burst, 100 per
  second); past it the connection ends with `GOAWAY(ENHANCE_YOUR_CALM)`. The header block is still decoded, as RFC 9113
  §4.3 requires: `aFewHeadersOnAResetStreamAreIgnoredAndTheTableStaysInStep` and
  `aFewStreamsOpenedAfterTheStopAreRefusedAndTheTableStaysInStep` check that the dynamic table the next request refers
  to is the one the client built.

## BUG-20261219-18 — HTTP/2: a `HEAD` answered with a body of unknown length ran the whole body and dropped it

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-http2-head-and-refused-streams`
- **Module**: `chappe-http` (`Http2Connection.sendResponse`), `chappe-api` (`Body.endsTheExchange`), `foy-core`
  (`PipelineEndBody`)
- **Symptom**: the router answers a `HEAD` with the `GET` handler of the path. When that handler returned a body of
  unknown length (`Body.ofOutputStream`, `Body.streaming`, `Body.of(InputStream)`), the HTTP/2 connection read it to its
  end and dropped every byte, with no bound of time or size: the writer of an export ran to its end, and an endless
  stream ran for as long as the connection stayed open, for a client that sent one small frame and downloaded nothing.
  Over HTTP/1.1 the same request never reads the body, as the contract of `Body.release()` says.
- **Minimal repro**: `Http2HeadRequestTest.aHeadNeverRunsTheWriterOfABodyOfUnknownLength` (the writer ran, and the
  stream did not end with its head), `Http2HeadRequestTest.aHeadStopsTheProducerOfAnEndlessBody` (the response never
  came), `Http2NoContentBodyUnitTest`.
- **Cause**: BUG-20261211-64 kept the read of such a body to its end, for Foy: the bridge hands a committed `HEAD`
  response a body that carries no byte and ends with the servlet pipeline, and ties the end of the stream to its read.
  The read applied to every body of unknown length, application bodies included.
- **Fix**: a response with no content (`HEAD`, `204`, `304`) does not read its body over HTTP/2: HEADERS with
  END_STREAM, then the body is released. `Body.endsTheExchange()` (default `false`) names the one body still read to its
  end with no byte sent: Foy's `PipelineEndBody` answers `true`, so the stream of a `HEAD` servlet lasts as long as its
  pipeline, as before (`ExchangeEndsWithPipelineEndToEndTest`).

## BUG-20261219-15 — TLS 1.3: a peer could send KeyUpdate messages without limit

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-tls-keyupdate-limit`
- **Module**: `chappe-http` (`SslHandler`)
- **Symptom**: a client that completed a TLS 1.3 handshake and sent KeyUpdate messages one after the other, which
  take a few bytes each, made the server derive new read keys for each, derive new write keys and write a record back
  when the message asked for an answer, which starts a write watchdog each time. The client's cost per message is
  lower than the server's, and nothing ended the connection: CPU, threads and writes of the server went to it for as
  long as the connection stayed open.
- **Minimal repro**: `TlsHandshakeHardeningTest.aTls13PeerThatFloodsKeyUpdatesIsDisconnected`: a TLS 1.3 client calls
  `SSLSocket.startHandshake()` 500 times in a loop, each call sending a KeyUpdate; the connection stayed open and kept
  serving. `SslHandlerProgressTest.aPeerThatFloodsKeyUpdatesIsDisconnected` does the same with a scripted engine.
- **Cause**: `SslHandler.handlePostUnwrap` ran the delegated task and the wrap of each post-handshake message the
  engine reported, with no count and no rate.
- **Fix**: a token bucket per connection (`PeerBudget`, as the HTTP/2 and WebSocket connections use): 32 messages in a
  burst, refilled at one per second. A real peer sends one per 2^24 records, or when its application asks for one,
  which is far below that. Past it, `SslHandler` closes the engine's outbound side and throws an `SSLException`, as
  for a TLS 1.2 renegotiation: the connection ends, with a `close_notify` and no alert saying why.
## BUG-20261219-16 — A WebSocket message partly received had no deadline: Pongs or empty fragments kept it in memory for ever

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-websocket-partial-message`
- **Module**: `chappe-http` (`WebSocketConnection`, `MessageBuffer`, `HttpConnection`)
- **Symptom**: a peer that sent the first fragment of a message, then a Pong or an empty continuation frame just under
  `readTimeout`, again and again, kept that fragment, and everything it had sent of the message, in memory until it
  stopped: up to `maxMessageSize` bytes per connection, 1,000 connections per client address by default. The buffer
  also grew by doubling without a bound, so a message of a little more than half the limit held up to twice the limit.
- **Minimal repro**: `WebSocketPartialMessageTest` (`chappe-http`): a first fragment, then a Pong every 100 ms, with a
  message timeout of 600 ms: the session was never closed. `MessageBufferTest`: 1 byte, half the limit, 1 byte.
- **Cause**: while a message was partly received, each read was bounded by `readTimeout`, and each frame, whatever it
  carried, made the next read start again. The fragments were gathered in a `ByteArrayOutputStream`, which doubles with
  no regard for the limit of the message.
- **Fix**: a message has a deadline, `readTimeout` from its first fragment, which nothing the peer sends moves. The
  thread that keeps the idle bound of the session enforces it: a Close frame with `1008`, then an abort if the peer's
  session does not end within the timeout (5 s at most). `onClose` reports `1008`. A new `MessageBuffer` doubles up to
  `maxMessageSize` and no further. A message sent as one frame has no deadline; a frame whose payload trickles is still
  bounded per read only (see the open point). A bound on the bytes all connections hold in partial messages is not
  added: the deadline and `maxMessageSize` per connection, with `maxConnectionsPerAddress` and `maxConnections`, bound
  it for now.
- **Open**: the payload of one frame, once its header arrived, is still bounded per read: a peer that sends one byte
  of it just under `readTimeout`, again and again, holds that frame. Closed by BUG-20270101-63 (2027-01-01).
## BUG-20261219-17 — `stop()` closed the socket of an HTTP/1.x request in progress as soon as the HTTP/2 streams ended

- **Date**: 2026-12-19
- **Status**: FIXED on `test/chappe-graceful-stop-deterministic`
- **Module**: `chappe-core` (`ChappeServer.stop`), `chappe-http` (`HttpConnection.awaitEnded`)
- **Symptom**: `stop()` promises that the HTTP/1.x request in progress is answered with `Connection: close`, but a
  client whose handler finished just as `stop()` ended its HTTP/2 drain read no response: the connection ended with
  no byte (`Http2GracefulStopTest.stopServesNoNewHttp11RequestWhileHttp2StreamsComplete`, about 1 run in 40 under
  load, more in CI). With no HTTP/2 connection at all, `stop()` cut the request in progress at once.
- **Minimal repro**: `Http2GracefulStopTest.stopLetsTheHttp11RequestInProgressCompleteAfterTheHttp2StreamsDid`: a
  handler held, `stop()` returns at once and the socket closes before the response.
- **Cause**: `stop()` waited for the HTTP/2 connections only (`drainHttp2`), then force-closed every live socket. The
  HTTP/1.x connections were told to stop (`shutdownGracefully`) but never waited for.
- **Fix**: after the HTTP/2 drain, `stop()` waits for each HTTP/1.x connection that was running to end
  (`HttpConnection.awaitEnded`), within the same `shutdownGracePeriod`, before it closes the sockets.

## BUG-20261219-44 — A filter added to a group after the group's routes did not guard them

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-group-filter-order`
- **Module**: `chappe-api` (`DefaultRouterBuilder.group`, `route`, `mount`, `filter`, `build`)
- **Symptom**: `group("/admin", a -> a.get("/users", list).delete("/users/{id}", del).filter(requireAdmin))` built a
  router where `GET /admin/users` and `DELETE /admin/users/42` ran without `requireAdmin`, with no message: an
  authentication filter written at the end of a group left its routes open. The same held for the mounts of a group,
  for a filter added to a group after a nested group, and, on the root builder, for a filter added after a mount. A
  call on the builder of a group kept past `group(...)` was dropped silently too.
- **Minimal repro**: `RouterFilterScopeTest` (`chappe-api`): a group whose filter answers `401` after its routes
  answered `200`.
- **Cause**: each route and mount copied the filters of its builder as they stood when it was registered. The root
  builder made up for it on routes only (the filters added later wrapped every route at request time); a group's
  builder handed its routes to its parent and its own filter list was dropped, and nothing made up for the mounts.
- **Fix**: a route or mount keeps its scope, the filter lists of the builders it sits in, and `build()` reads them:
  every filter added to a builder guards all its routes and mounts, and those of the groups inside it, whatever the
  order of the calls. A filter added more than once to the builders of a route (in a group and at the root) runs
  once, at its outermost place. The builder of a group throws `IllegalStateException` on `route`, `mount`, `filter`
  and `group` once `group(...)` has returned, and on `notFound` always: a group's `notFound` handler was ignored
  without a message too. `filter(null)` throws at once. Behaviour change: the filters nest by scope, the outer builder's first, then in the
  order they were added, for every route alike. A root filter added after a route used to wrap that route outside
  the filters added before it, and now sits after them, as it does for the routes registered after it. A root
  filter added after a mount now guards it.

## BUG-20261219-12 — The log of a connection's I/O error wrote the exception message as it came

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-log-hardening`
- **Module**: `chappe-core` (`ChappeServer.connectionErrorText`)
- **Symptom**: when a connection ended with an I/O error, such as a TLS handshake the JSSE provider refused, the
  DEBUG line of the server appended `getMessage()` as it was. A handshake failure can quote what the client sent (a
  server name it refused), so a client could put a CR LF and a line of its own in the log, or a control sequence for
  the terminal of whoever reads it. `HttpConnection` and `Http2Connection` already escape the same kind of text.
- **Minimal repro**: `ConnectionErrorTextTest.controlCharactersOfTheMessageAreEscaped`: a message with a CR LF and an
  ESC was written with them in the line.
- **Cause**: the one log line of `ChappeServer` that carries client-shaped text did not go through `LogText`.
- **Fix**: the message goes through `LogText.escaped`, cut after 256 characters (`HandlerFailureLog.MESSAGE_MAX`),
  as in the HTTP/1.1 and HTTP/2 connections. `io.vidocq.chappe.api.internal` is exported to `io.vidocq.chappe.core`
  too.

## BUG-20261219-11 — A refused WebSocket handshake wrote a WARNING with the whole origin and path, with no ration

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-log-hardening`
- **Module**: `chappe-api` (`DefaultRouterBuilder`, `WebSocketRefusalLog`, `LogRation`)
- **Symptom**: each handshake the origin policy refused (the default is the server's own origin) wrote a WARNING
  naming the client's `Origin` and the request path, as long as the client sent them and with each byte above 0x7F
  written as several characters, so a request head of 8 KiB could write a line of tens of KiB. A client could repeat
  the request on one connection and fill the log.
- **Minimal repro**: `WebSocketOriginTest.theWarningCutsAndEscapesALongOriginAndPath`: a handshake with a 4,000
  character origin and path wrote a line of more than 8,000 characters. `WebSocketRefusalLogTest` checks the ration.
- **Cause**: the line was built from the raw values and written for every refusal, where the log of a failed handler
  (`HandlerFailureLog`) already cuts its values and rations its WARNING lines.
- **Fix**: `WebSocketRefusalLog` escapes the origin and the path and cuts each after 256 characters, and rations the
  WARNING lines as `HandlerFailureLog` does (10 at once, then one per second): a refusal past them is logged at DEBUG,
  and the next WARNING line counts those. The ration is a class of its own, `LogRation`, which both logs use.

## BUG-20261219-13 — HTTP/2: the connection receive window was credited as DATA arrived, so unread request bodies were bounded per stream only

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-http2-flow-control`
- **Module**: `chappe-http` (`Http2Connection.handleData`, `Http2Stream.offerData`, `Http2BodyInputStream`)
- **Symptom**: the stream receive window already reopened as the handler read the body (CHAPPE-024), but the connection
  window was given back on receipt. What one connection buffered of request bodies nobody reads was bounded by 100
  streams (`SETTINGS_MAX_CONCURRENT_STREAMS`) times 64 KiB, about 6.4 MiB, and `maxConnectionsPerAddress` (1,000) of
  them held about 6 GiB of heap for one client. A handler that does not read its body (a static file, a route that
  ignores it) keeps it queued until its response ends, and a response held by a closed stream window lasts as long as
  the client wants.
- **Minimal repro**: `Http2RequestFlowControlTest.theConnectionWindowIsNotCreditedForABodyNobodyReads`: three streams
  of 64 KiB the handler never reads; the server sent a connection `WINDOW_UPDATE` for them at once.
  `unreadBodiesOfManyStreamsStopAtTheConnectionWindow` sends four such streams and a fifth: the connection ends with
  `GOAWAY(FLOW_CONTROL_ERROR)`; before, it never did.
- **Cause**: `replenishConnectionWindow()` ran after every DATA frame, whether or not any handler read the bytes.
- **Fix**: the connection window is credited as the application consumes the body, as the stream window is. Each
  stream counts the body bytes it queued and the reader has not consumed (`Http2Stream.unreadBytes`); `bodyRead` gives
  what the reader consumed back to the connection (`Http2Connection.creditConnectionWindow`), and a stream that ends
  with its body unread (response sent, reset, connection closed, body rejected for its size) gives back the rest, once.
  Bytes that are not queued (padding, DATA for a stream that is gone, a body dropped for its size) are given back at
  once. The `WINDOW_UPDATE` goes out once half a stream window (32 KiB) is owed, or when the peer holds less than 16 KiB of it
  and 1 KiB is owed (whatever is owed once it holds none), so a stream nobody reads cannot keep the credit another
  stream earned and a reader of single bytes makes no frame per byte. The connection thread re-checks what is owed
  after each DATA frame it counts against the window, so a credit earned while the window was still wide is sent once
  later DATA spends it. A connection that closes writes no more `WINDOW_UPDATE` for the bodies its streams drop. The connection window
  is now 256 KiB (four stream windows, opened with a `WINDOW_UPDATE` once the client's `SETTINGS` were acknowledged),
  so a few streams still upload at full speed together: a connection holds at most that much unread body, whatever its
  number of streams, instead of 6.4 MiB.
- **Visible to clients**: a server `WINDOW_UPDATE` on stream 0 right after the `SETTINGS` acknowledgement. A client that
  overruns the stream window while the connection window is still open still gets `RST_STREAM(FLOW_CONTROL_ERROR)`;
  one that overruns the connection window gets `GOAWAY(FLOW_CONTROL_ERROR)`. A request body nobody reads holds up to
  64 KiB of the connection window until its response ends, so a handler that stays silent on a stream with 256 KiB of
  such bodies stops the uploads of the others on that connection until one of them ends.
- **Not changed**: no bound across connections (256 KiB times `maxConnections` in the worst case); the HTTP/2 `HEAD`,
  reset-stream and TLS bounds.

## BUG-20261219-14 — HTTP/2: connection `WINDOW_UPDATE`s of a few bytes and padded DATA frames with no data were not counted

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-http2-flow-control`
- **Module**: `chappe-http` (`Http2Connection.handleData`, `handleWindowUpdate`, `tryReserveSendWindow`, `awaitConnectionWindow`)
- **Symptom**: (a) a client that left the connection send window closed and then opened it one byte at a time
  (`WINDOW_UPDATE` of 13 bytes on the wire) woke every sender parked on it, up to 200 per connection, and one of them
  wrote and flushed a DATA frame of one byte, again and again; the connection was never cut. (b) The guard on DATA
  frames that carry nothing (CVE-2019-9518) counted a frame only when it had no flow-controlled byte; a PADDED frame with
  a pad length of 0 and no data has one (the pad length byte), which is given back at once, so a run of them was
  never counted or bounded.
- **Minimal repro**: `Http2ControlFrameFloodTest.aConnectionWindowOpenedAByteAtATimeMakesNoOneByteFrames` (500
  one-byte credits made hundreds of small DATA frames), `aFloodOfOneByteConnectionCreditsEndsTheConnection`,
  `aFloodOfPaddedDataFramesWithNoDataEndsTheConnection` and `...OnAResetStreamEndsTheConnection`.
- **Cause**: the floor a frame waits for (`sendFloor`: its remaining bytes, 1 KiB, or half the peer's initial window)
  applied to the stream window only, and a connection credit always woke every waiter; the empty-DATA check used the
  flow-controlled length, padding included, instead of the data length.
- **Fix**: a frame waits for the connection window to hold the same floor as for the stream window, so a window opened a
  byte at a time makes no small frame (a write's tail, smaller than the floor, is still sent). A connection
  `WINDOW_UPDATE` wakes the waiters only when the window it made holds what one of them waits for (decided on the
  value the credit produced, not on a later read, which a sender that was not waiting may have emptied; the floor a
  waiter waits for follows a change of `SETTINGS_INITIAL_WINDOW_SIZE`); one that serves none of
  the senders waiting for it counts against the same budget as the other frames that serve no request (1,000 at once,
  then 100 a second), and a peer past it gets `GOAWAY(ENHANCE_YOUR_CALM)`. A DATA frame with no data byte that does not end
  its stream counts, padded or not, on an open stream and on a stream the server reset. Credits that are not
  waited for are not counted, nor are the credits of a stream: a reader that gives a byte back at a time is served as
  before (`aWindowOfOneByteOpenedAByteAtATimeIsServed`).
- **Visible to clients**: a response write waits until the connection window holds 1 KiB (or what is left of the write,
  or half the client's initial window) instead of sending the last bytes of a window: a client has to credit the
  connection window once it consumed half of it, as every common client does.
- **Not changed**: a 1-byte DATA frame on a stream the server reset is still ignored without being counted (it
  consumes and gives back window at once); the credits of a client whose `SETTINGS_INITIAL_WINDOW_SIZE` is 1 wake the
  senders each time, as the floor is then one byte.

## BUG-20261219-43 — The router matched the raw request path: `..`, `//` and `/./` got past path-scoped filters

- **Date**: 2026-12-19
- **Status**: FIXED on `fix/chappe-normalised-path` for the router; OPEN for two spellings a file system reads
  (below)
- **Module**: `chappe-api` (`DefaultRouterBuilder.CompiledRouter.handle`, `PathNormalization`)
- **Symptom**: `Request.path()` is the request target as it came, over HTTP/1.1 and HTTP/2, and nothing resolved
  its dot or empty segments before the router. The router compared it as a plain string, so `GET /public/../admin/x`
  matched a `/public/*` route, `GET /admin/../public/x` an `/admin` mount, and `/api/admin/../users/42` the template
  `/api/admin/{tenant}/users/{id}` with `tenant` = `..` (`%2e%2e` was captured, then decoded to `..`). A front proxy
  that resolves dot segments before it applies its path rules, and forwards the raw target, saw `/admin/x`,
  `/public/x` and `/api/users/42`. `StaticFileHandler` refused `..` but dropped empty and `.` segments itself, so
  `GET //admin/secret.txt` or `/./admin/secret.txt` missed a group `/admin` and its authentication filter, fell to a
  `/` mount, and was served `admin/secret.txt` without the filter. Behind mounts that keep their prefix, as Foy is
  mounted, `/admin;x/secret`, `/;x/admin/secret` and `/%61dmin/secret` missed the `/admin` group the same way, and
  the Servlet container behind the `/` mount, which drops path parameters and decodes escapes, served
  `/admin/secret`.
- **Minimal repro**: `NormalizedPathRoutingTest`: `Router.builder().group("/admin", a -> a.filter(requireLogin)
  .mount("/", site, false)).get("/public/*", …).mount("/", site)`; `GET /admin/secret.txt` got 401, while
  `//admin/secret.txt`, `/./admin/secret.txt` and `/public/../admin/secret.txt` got 200 (the file, or the public
  route), over HTTP/1.1 and HTTP/2. `PathNormalizationTest` covers the normalization alone.
- **Cause**: the router picked a route on the raw path, and `StaticFileHandler` behind it resolved another spelling
  of it. Cassini had fixed the same class of defect in its own router (BUG-20261209-143); Chappe's router was left as
  it was.
- **Fix**: the router reads the path once, before it picks a route, into a routing key: a `.` segment is removed, a
  `..` segment removes the one before it (RFC 3986 §5.2.4), an empty segment is folded, a trailing slash kept; then the
  path parameters of each segment are dropped and the escaped unreserved characters decoded (RFC 3986 §6.2.2.2), as a
  Servlet container reads the path; the other escapes and the query are left as they came. Routes, groups, mounts and
  captures are chosen on that key. A route, every filter, a mount that strips its prefix and the `notFound` handler
  get it in `path()`, `pathInfo()` and the path of `uri()`; only the handler of a mount that keeps its prefix (Foy,
  Cassini) gets the raw target, on the request its filters pass on, so a Servlet container keeps a raw
  `getRequestURI()` and resolves the path under its own specification. A path that does not resolve within the root
  (`/..`, `/a/../..`), and a dot segment spelt another way, as Cassini refuses it (percent-encoded dots, path parameters
  `..;x`, cut by `%2F`, `%5C` or a backslash), get `400` from the router before any filter, a mount that keeps its
  prefix included. A path with nothing to resolve is routed as it came, without a copy. The connection does not
  normalize: a handler set on the server without a router, and a `Filter` applied to it there, still see the raw
  target; `StaticFileHandler` used alone folds `//` and `/./` and refuses `..` itself, as before. Documented in
  Reference and Migration. A `{param}` value holding `a%2F.` or `a%2F..` now gets `400` too.
- **Open**: two spellings are not part of the routing key and still reach a `StaticFileHandler` behind a `/` mount
  without the filters of a narrower group: a backslash that is not around a dot segment (`/admin\secret.html`), which
  a Windows file system reads as a separator, and a path whose case differs from the file's (`/ADMIN/secret.html`) on
  a case-insensitive file system (Windows, macOS by default). The Reference warns against guarding part of a static
  tree with a group filter on such a system.

## BUG-20261216-20 — HTTP/2: a window opened just enough for every other write gave each write a new wait

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-window-stall-decay`
- **Module**: `chappe-http` (`Http2Stream.sent`, `Http2Stream.sendStallLeft`, `Http2Connection.awaitStreamWindow`)
- **Symptom**: the gap BUG-20261210-82 left open. A response written in small writes waited for its stream window
  `writeTimeout` in all while it sent fewer than 1 KiB, but each write that went through without waiting started a
  new wait. A client that opened the window just enough for two writes, just under `writeTimeout` apart, made one
  write wait and let the next through, and held the response, its thread and its body for as long as it liked: about
  two small writes per `writeTimeout`, on every stream of every connection (100 streams times `maxConnections`).
- **Minimal repro**: `Http2SlowPeerTest.aWindowOpenedJustEnoughForEveryOtherWriteIsCut`: a gRPC handler sends 40
  empty messages (5 bytes each on the wire), `SETTINGS_INITIAL_WINDOW_SIZE` 0, the stream window opened 10 bytes
  every 300 ms, `writeTimeout` 400 ms: all 40 went out and the call ended OK, never reset. `Http2StreamSendStallTest`
  checks the accounting without a clock.
- **Cause**: `Http2Stream.sent` cleared the time waited at the end of each write that did not wait, as it does when
  1 KiB was sent: what it cleared was forgotten.
- **Fix**: a write that goes through without waiting still starts a new wait of `writeTimeout`, so a stream whose
  writes wait now and then (Server-Sent Events, a gRPC stream under backpressure) is not cut; but the waits it
  forgives add up until the stream sends 1 KiB, and what they add up to past one `writeTimeout` counts against the
  time left for every later wait. A stream thus waits at most `writeTimeout` at a time, and at most twice
  `writeTimeout` in all per 1 KiB it sends, however its writes alternate. Past it the stream is reset with
  `RST_STREAM(CANCEL)`, as before. What a client must let through for a response of small writes: 1 KiB per
  `writeTimeout` of waiting, or per twice `writeTimeout` when writes alternate between waiting and not, instead of two
  writes per `writeTimeout`; for writes of 1 KiB or more, 1 KiB per `writeTimeout` of waiting, unchanged. No new
  setting: the bound follows `writeTimeout`, and a slow reader of a large response is not affected, as each 1 KiB it
  reads starts afresh. Not changed: a client that credits 1 KiB per `writeTimeout` still holds a stream; the
  connection window is bounded as before (it has no wait a write can clear).

## BUG-20261216-21 — One host could take every connection of `maxConnections` and keep the others out

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-connection-cap-per-client`
- **Module**: `chappe-api` (`ServerConfig`, `Server.Builder`), `chappe-core` (`ConnectionSlots`, `AcceptLoop`,
  `ChappeServer`, `ChappeServerBuilder`), Vidocq runtime (`ServerLimits`, `ChappeServerBootstrap`)
- **Origin**: review of the connection bounds, the trade-off left open by BUG-20261210-81
- **Symptom**: `maxConnections` (10,000 by default) counted every connection the same, whoever opened it. One host
  that kept 10,000 connections alive and cheap (one keep-alive request a minute under `idleTimeout`, an HTTP/2 stream
  trickling at the floor of the timeouts, a WebSocket whose application called `setMaxIdleTimeout(0)`) stopped the
  server accepting any other client until they ended: the others waited in the backlog, then were refused by the
  operating system.
- **Minimal repro**: `ConnectionLimitPerAddressTest.oneHostCannotTakeEverySlotOfTheServer`: `maxConnections` 3,
  `maxConnectionsPerAddress` 2, one host holds two connections and opens a third; without the limit per address the
  third took the last slot (3 in use where 2 were expected).
- **Cause**: no count per client address; the documented answer was a front proxy with a per-address limit.
- **Fix**: `maxConnectionsPerAddress` (default 1,000, a tenth of `maxConnections`; `-1` for no limit, `0` and below
  `-1` refused; `ServerConfig` component, the former 16-argument canonical constructor kept with the default, and a
  `Server.Builder` default method). A client address is an IPv4 address or an IPv6 /64 prefix, the key HTTP/2 already
  charges orphaned handlers to. `ConnectionSlots` counts the slots of each address under the same lock as the total,
  and drops an address with its last connection. The address is only known once the connection is accepted, so the
  accept loop closes a connection of an address at its limit right after `accept()`, before its setup, and it takes
  no slot; a connection whose address cannot be read counts against `maxConnections` alone. The `WARNING` names the
  address (the /64 prefix of an IPv6 one), the first time and then at most once a minute: nothing is logged per
  connection. The slot taken for a dispatched connection is given back once, with its address, through a callback
  the accept loop hands the dispatcher. `Server.Builder.exemptFromAddressLimit(Predicate<InetAddress>)` names the
  addresses the limit does not apply to: a reverse proxy's address carries every client it forwards. The Vidocq
  runtime reads `vidocq.http.max-connections-per-address`, and a listener that trusts proxies
  (`vidocq.http.proxy.trusted`, or its own `proxy.trusted`) exempts exactly those: a listener that a proxy and direct
  clients both reach keeps the limit for the direct ones.
- **Left open**: clients behind one NAT share one allowance, and so do IPv6 link-local clients (`fe80::/64`) and the
  Teredo clients of one Teredo server; a host with many addresses (several IPv4 addresses, several IPv6 /64) gets one
  for each, so 10 addresses still fill the default limit; behind a trusted proxy the proxy must limit per client
  itself. Shorter idle timeouts near the limit were not added: a connection kept alive within
  its timeouts still holds its slot as long as it lives.

## BUG-20261216-12 — gRPC client: a response field holding CR, LF or NUL reached the caller

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-header-values`
- **Module**: `chappe-grpc-client` (`ClientConnection.onHeaders`), `chappe-http` (`internal.Http2Fields`,
  `Http2Connection`)
- **Symptom**: `GrpcClient` stored every response header and trailer field as the server sent it. A value holding CR,
  LF, NUL or another control, a value with leading or trailing whitespace, or a name with an uppercase letter reached
  `GrpcResponse.headers()`, `trailers()` and, through `grpc-message`, `statusMessage()`; a caller that logs or forwards
  them wrote what the server chose, line breaks included. RFC 9113 §8.2.1 makes such a response malformed.
- **Minimal repro**: a server answers a call with `HEADERS(:status 200, content-type application/grpc,
  x-a "a\rb")`, one message and `grpc-status: 0`: the call is OK and `headers().firstOrNull("x-a")` is `"a\rb"`. Same
  with `grpc-message: "a\r\nb"` in the trailers: `statusMessage()` is `"a\r\nb"`.
- **Cause**: the client decoded the HPACK block into its fields without any field check; the server's HTTP/2
  connection had the RFC 9113 §8.2.1 rule (BUG-20261209-118, BUG-20261211-03) as a private method.
- **Fix**: the rule moves to `io.vidocq.chappe.http.internal.Http2Fields.isWellFormed`, exported to the gRPC client;
  the server's HTTP/2 connection calls it unchanged. The client checks every field of a response header or trailer
  block (an informational one too): one that is not well-formed is a stream error, `RST_STREAM(PROTOCOL_ERROR)`, and
  the call ends `INTERNAL` with a status message that does not quote the field; the connection serves the next call.
  Checked on the server side, with no change: HTTP/2 requests (header and trailer fields, pseudo-headers included)
  already reset their stream with `PROTOCOL_ERROR` for the same fields, and HTTP/1.1 already refuses NUL, CR, LF and
  other controls in a field value (BUG-20261205-104). Not changed: a `grpc-message` is percent-decoded, so its decoded
  text may still hold any character; a caller that logs `statusMessage()` escapes it. Tests:
  `GrpcClientProtocolTest.a_malformed_response_field_resets_the_stream`, `Http2FieldsTest`.

## BUG-20261216-13 — A malformed percent escape: `queryParams()` threw (500), and a capture's decode hid later routes

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-query-escapes`
- **Module**: `chappe-http` (`HttpRequestImpl.queryParams`), `chappe-api` (`DefaultRouterBuilder.CompiledRouter`)
- **Symptom**: (1) `GET /search?q=%zz`: a handler that read `queryParams()` got the `IllegalArgumentException` of
  `URLDecoder`, answered `500` and logged at `WARNING`, for a client's mistake, over HTTP/1.1 and HTTP/2. (2) With
  the routes `/{a}/edit/{b}` then `/legacy%zz/view/{b}`, `GET /legacy%zz/view/1` was answered `400` by the first
  route, which does not match it: the capture `legacy%zz` was decoded before its later literal segment `edit` was
  compared. A later route, a mount or the 404 never saw such a request.
- **Minimal repro**: `HttpRequestImplQueryParamsTest` (chappe-http), `RouterMalformedEscapeTest` (chappe-api),
  `MalformedEscapeRoutingTest` (chappe-tests, HTTP/1.1 and HTTP/2).
- **Cause**: `parseQueryString` decoded with `URLDecoder`, which throws on a malformed escape. `matchSegments`
  decoded each captured segment as soon as it reached it, and the router answered `400` on a malformed one before
  the rest of the pattern was compared (the fix of BUG-20261213-02).
- **Fix**: the query string is decoded as the WHATWG URL Standard decodes `application/x-www-form-urlencoded`: `+`
  is a space, `%` and two hex digits a byte, and a `%` that starts no such escape stays as it is. The router matches
  each pattern on the path as it came, its literal segments and the path's compared as plain strings (RFC 3986
  §6.2.1), splits the path first and decodes the captured segments afterwards (RFC 3986 §2.4), only once the whole
  pattern matched and its method was chosen: a malformed escape there is still `400`, without running the handler
  and without a log; any other path goes on to the later routes, the `405`, the mounts and the 404.
- **Behaviour change**: a malformed escape in a capture of a path that matches only routes of other methods now gets
  `405 Method Not Allowed` with its `Allow` header, where it got `400`: the method is chosen before the capture is
  decoded.
- **Known limits, unchanged by this fix**: a `+` in a captured path segment is still decoded to a space
  (`URLDecoder`), which RFC 3986 does not do in a path; the hex digits of an escape are not normalised, so
  `/caf%c3%a9` does not match a literal route `/caf%C3%A9`; and `/%61dmin` does not match a literal route `/admin`,
  as before (a filter on `/admin` alone does not see it).

## BUG-20261216-15 — gRPC: a lost cancellation left its stream open on the server, and a call with an empty request was never answered

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-grpc-cancel-empty-body`
- **Module**: `chappe-grpc-client` (`ClientConnection`), `chappe-http` (`Http2Connection.completeHeaders`)
- **Symptom 1 (client)**: a call whose deadline expires resets its stream with `RST_STREAM(CANCEL)`, written under the
  lock that orders the `HEADERS` of the connection. When that lock stayed held past `writeTimeout` (the `HEADERS` of
  another call, with large metadata, going out to a server that reads slowly but steadily), the reset was dropped
  without a trace: the stream stayed open on the server until the connection ended. Closing a TLS connection also
  ran under the connection's lock, and its `close_notify` could wait behind a stalled write for up to the write
  timeout, holding every call and the reader.
- **Symptom 2 (server)**: a gRPC call over HTTP/2 whose request `HEADERS` frame carries `END_STREAM`, with no `DATA`
  frame (legal HTTP/2, an empty request), was never answered: its handler stayed blocked in `receive()` until the
  stream idle timeout. `HEADERS` followed by an empty `DATA` frame with `END_STREAM` worked.
- **Minimal repro**: (1) `writeTimeout(300 ms)`, a call with a 1 s deadline whose HEADERS reached a server that does
  not answer, then the HEADERS lock held past the deadline and the write timeout: the server never sees a
  `RST_STREAM` for the call nor the end of the connection. (2) A `Router.grpc` handler that calls `receive()`, and a raw HTTP/2 client that sends the call's
  `HEADERS` with `END_STREAM`: no response within 5 s.
- **Cause**: (1) the cancel thread returned when `tryLock` timed out, and ignored a failed write. (2) END_STREAM on
  `HEADERS` half-closed the stream but did not end its body queue (`signalEndStream`): the gRPC call reads the
  stream's body whatever the `HEADERS` said, and waited for a DATA frame that never came.
- **Fix**: (1) a reset that cannot be written within `writeTimeout` closes the connection (the TCP socket first, so a
  stalled write ends at once): the server ends the stream with it, and a `WARNING` is logged once per connection. The
  cause is recorded before the socket is closed, so the calls left end `UNAVAILABLE` with `… a cancellation could not
  be written within <n> ms` (or `… was interrupted before it was written`), not with the bare socket failure the
  reader or a blocked sender would see. A reset whose write fails ends the connection too. A TLS socket is closed on
  a virtual thread of its own, outside the lock. On a busy connection with a short write timeout, one reset that
  waits past it ends every call in flight there. (2) END_STREAM on `HEADERS` also ends the request body: `receive()`
  returns `null` at once, and the handler answers with the status it chooses. Tests: `GrpcClientCancelResetTest`
  (holds the HEADERS lock to make the reset wait), `Http2GrpcTransportTest.aCallWhoseHeadersEndTheRequestReadsNoMessageAndIsAnswered`.

## BUG-20261216-16 — Four handler failures still logged a stack trace at WARNING without a ration; the order of `Body.release()` was not a contract

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-log-and-release-contract`
- **Module**: `chappe-api` (`DefaultRouterBuilder.grpcWebFailureMessage`, `Body`), `chappe-http`
  (`GrpcCallRunner.failureMessage`, `HttpConnection.serveUpgraded`, `HttpConnection.respond`,
  `WebSocketConnection.safeError`)
- **Symptom**: BUG-20261213-01 sent the failure of a handler answered `500` through one escaped, bounded, rationed
  line. Four other handler failures kept the old log, a `WARNING` with the stack trace and no ration: a gRPC handler
  over HTTP/2 (`gRPC handler failed`), a gRPC-Web handler over HTTP/1.1 (`gRPC-Web handler failed`), the handler of a
  `ConnectionUpgrade` (`Upgrade handler error, closing the connection`) and a `WebSocketHandler` callback
  (`WebSocket handler error`). A client that can make such
  a handler fail wrote kilobytes of log per request, and the exception's message, which may quote the request, went
  into the log unescaped. The `WARNING` of an invalid response head carried the exception's message unescaped and
  uncut. Separately, the Javadoc of `Body.release()` said the release runs on every exit, not that over HTTP/1.1 it
  runs before the server reuses its request object for the next request of the connection. Chappe kept that order
  (`HttpConnection.exchange` resets the request at the start of the next exchange, after `releaseBody`), and Foy ends
  the servlet request from the release, but nothing held it as a contract.
- **Minimal repro**: `UpgradeAndGrpcWebFailureLogTest` (chappe-tests): a gRPC route over HTTP/2, a gRPC-Web route,
  an upgrade route and a WebSocket route whose handler throws an exception whose message holds CR, LF and `0x9B`: each logged a `WARNING`
  with the stack trace and the raw message, and nothing at `DEBUG`.
- **Cause**: the four sites called `LOG.log(WARNING, text, throwable)` directly; `HandlerFailureLog` and `LogText`
  lived in `chappe-http`, out of reach of the router of `chappe-api`.
- **Fix**: `HandlerFailureLog` and `LogText` move to `io.vidocq.chappe.api.internal` (exported to
  `io.vidocq.chappe.http` alone). `HandlerFailureLog` takes the name of the handler and what the server did about the
  failure: `The gRPC handler of POST /svc/M failed (…), call ended INTERNAL`, `The gRPC-Web handler of POST
  /svc/Method failed (…), call ended INTERNAL`, `The upgrade handler of GET /u failed (…), connection closed`, `The
  WebSocket handler of GET /ws failed (…), reported to onError`, with the same escape, cut, stack trace at `DEBUG`,
  and one ration shared by every kind of handler failure. The invalid response head line escapes and cuts its
  message. The Javadoc of `Body.release()` and the concepts page say that over HTTP/1.1 the release runs on the
  connection's thread, after the response and its trailers were written, or their write failed, and before the
  request object is reused and the next request parsed or handled, on every exit. `BodyReleaseOrderTest`
  (chappe-tests) holds it: a chunked response with trailers, `HEAD`, `204`, `304`, a write that failed, and a
  response to a body malformed or too large; each release runs on the handler's thread, sees its own method, path
  and header, and the pipelined next request runs after it. An upgrade (`ConnectionUpgrade`, `WebSocketUpgrade`)
  always carries an empty body, so the contract names no upgrade exit.

## BUG-20261216-14 — gRPC-Web client: a text body of several padded Base64 segments failed, and a trickled body was never cut

- **Date**: 2026-12-16
- **Status**: FIXED on `fix/chappe-grpcweb-client`
- **Module**: `chappe-api` (`client.GrpcWebClient`)
- **Symptom**: (1) in `Mode.TEXT`, a call whose response holds a message of 512 KiB failed with
  `IllegalArgumentException: Input byte array has incorrect ending byte`: the client could not read the large
  responses of Chappe's own `grpcWeb` routes. (2) `timeout` bounded the wait for the response headers only: a server
  that then sent its body a byte now and then held the call, and its thread, for as long as it liked; the size limit
  of BUG-20261213-07 bounds the bytes, not the time.
- **Minimal repro**: (1) `GrpcWebClientSelfLoopTest.aTextResponseOfSeveralPaddedChunksIsRead`: a `grpcWeb` handler
  sends a 512 KiB message, then a 1-byte one, to a TEXT client. (2)
  `GrpcWebClientBodyTest.aBodyThatTricklesIsCutAtTheBodyTimeoutWhateverItsPace`: a fake server sends the response
  headers, then one byte every 50 ms of a 100,000-byte body.
- **Cause**: (1) the server encodes each frame on its own (`GrpcWebBufferedCall.writeChunk`), so the body is a run of
  Base64 segments, each with its padding, as the gRPC-Web protocol allows; the client decoded the whole body as one
  Base64 string, which takes padding only at its end. Any message whose framed length is not a multiple of 3 failed.
  (2) The JDK `HttpRequest.timeout` stops at the response headers, and nothing bounded the body.
- **Fix**: (1) the text body is decoded as it arrives, segment by segment: a segment ends with each quad holding a
  `=`, bytes short of a quad wait for the next chunk, and a last quad without its padding is still accepted. The size
  limit now counts the decoded bytes, not an estimate of the Base64 length. A body that is not Base64 fails the call
  with an `IOException` (an `IllegalArgumentException` escaped before); line breaks (MIME Base64) are not accepted.
  The body of a response whose status is not `200` is not read: the call fails with `HTTP <status> from gRPC-Web
  endpoint …`, never with a Base64 error on a proxy's error page. (2) `GrpcWebClient.Builder.bodyTimeout(Duration)`,
  30 s by default (`DEFAULT_BODY_TIMEOUT`): the whole body must arrive within it from the response headers, or the
  call stops reading, cancels the exchange and returns `DEADLINE_EXCEEDED`; `Duration.ZERO` or a negative value
  removes the bound, and a duration past what nanoseconds count is saturated to about 292 years. A call may thus last
  up to `timeout` + `bodyTimeout`, 60 s by default; a server stream longer than 30 s must raise it. Tests:
  `Base64ChunksTest` (every split of three padded segments into chunks, a last quad without padding, a line break),
  `GrpcWebClientSelfLoopTest.aTextResponseOfSeveralPaddedChunksIsRead`, `GrpcWebClientBodyTest` (padded segments cut
  every 3 bytes, a body that is not Base64, a `502` in text mode, a stalled body that also closes the connection, a
  trickled body, no bound with a zero, negative or over-long `bodyTimeout`).

## BUG-20261213-12 — WebSocket routes: the same-origin check could not refuse an `http://` page on a TLS server

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-ws-origin-scheme` (opt-in; the default is unchanged)
- **Module**: `chappe-api` (`WebSocketOrigins`, `DefaultRouterBuilder.WebSocketRoute`)
- **Symptom**: on a server that terminates TLS itself, a native WebSocket route (`Router.Builder.webSocket`) accepts a
  handshake whose `Origin` is `http://` with the server's host and port. A page served over plain HTTP from that host,
  which anyone on the network path can alter, can then open a WebSocket to the TLS server with the user's cookies.
  No policy could refuse it: the same-origin rule compares host and port only.
- **Minimal repro**: a TLS server with `Router.builder().webSocket("/ws", h)`, a handshake over TLS with
  `Origin: http://127.0.0.1:<port>`: `101`.
- **Cause**: `WebSocketOrigins.isServerOrigin` ignores the scheme on purpose, so that a TLS-terminating proxy that
  keeps `Host` and forwards over plain HTTP (an `https://` origin on a cleartext connection) works with the default
  policy; the policy did not know the connection, so it could not compare the scheme even when asked.
- **Fix**: `WebSocketOrigins.requireSameScheme()` returns a policy whose server origin must also have the connection's
  scheme (`https` when `Request.isSecure()`, `http` otherwise; a request a trusted proxy forwards as `https` is
  secure). `allows(origin, host, secure)` is the rule with the connection, and the WebSocket route calls it with
  `request.isSecure()`; `allows(origin, host)` keeps the rule without the scheme check. Listed origins already matched
  their scheme, and `any()` is unchanged. The default policy still ignores the scheme: no behaviour change unless the
  option is set. Not exposed as a Vidocq configuration key, and the Jakarta WebSocket origin check of Foy has no such
  option (both since BUG-20261214-28: the key `vidocq.websocket.require-same-scheme`). Tests: `WebSocketOriginsTest` (`requireSameScheme*`, `theSchemeIsIgnoredByDefault`), `WebSocketOriginTest`
  (`anHttpOriginOfTheSameHostGets101OnTlsByDefault`, `requireSameSchemeRefusesAnHttpOriginOnTls`,
  `requireSameSchemeRefusesAnHttpsOriginOnCleartext`).
- **Cross-reference**: Foy BUG-20261219-47 (`foy/BUG.md`). In the Vidocq runtime the native routes now have
  `requireSameScheme` by default (`vidocq.websocket.require-same-scheme` is `true` unless set to `false`); a router
  built with this API keeps the default above. `WebSocketOrigins.requireSameScheme(String setting)` names the setting
  that turns the check off, and the refusal WARNING of a handshake refused for its scheme alone says so and names it
  (`WebSocketOriginsTest.theSchemeSwitchIsTheMethodUnlessASettingIsNamed`,
  `aRefusalForTheSchemeIsTheServerOriginOnTheOtherScheme`; `WebSocketOriginTest.aRefusalForTheScheme*`).

## BUG-20261213-03 — Access log: the client of `X-Forwarded-For` was the leftmost entry, and a CIDR list could not narrow the trusted peers

- **Date**: 2026-12-13
- **Status**: FIXED
- **Module**: `chappe-api` (`Filter.accessLog`)
- **Symptom**: behind a proxy that appends the address it saw to `X-Forwarded-For` (nginx `$proxy_add_x_forwarded_for`,
  most load balancers), a client that sends `X-Forwarded-For: 198.51.100.66` is logged as `198.51.100.66`, not as its
  own address. And `Filter.accessLog(sink, List.of("10.0.0.0/8"))` still trusted the forwarding headers of a loopback,
  private or link-local peer outside `10.0.0.0/8`: any host of the local network could choose the address and user of
  its log line. An entry that was not an address (`evil - forged`) was logged as it came.
- **Minimal repro**:
  ```java
  Handler h = Filter.accessLog(lines::add).apply(_ -> Response.ok("ok"));
  // peer 127.0.0.1, X-Forwarded-For: 198.51.100.66, 203.0.113.9  -> logged 198.51.100.66
  Handler n = Filter.accessLog(lines::add, List.of("10.0.0.0/8")).apply(_ -> Response.ok("ok"));
  // peer 192.168.1.20, X-Forwarded-For: 203.0.113.9              -> logged 203.0.113.9
  ```
- **Cause**: the filter took the first entry of the header, the one the client writes; the configured CIDRs were added
  to the loopback/private/link-local default instead of replacing it; the entries were not parsed.
- **Fix**: the client is the rightmost `X-Forwarded-For` entry that is not a trusted proxy; the walk stops at an entry
  that is not an IP literal (parsed with `InetAddress.ofLiteral`, never a lookup) and logs the proxy to its right; when
  every entry is trusted, the leftmost one is logged. Several `X-Forwarded-For` lines are joined into one list first
  (only the first line was read, so a client's line still won behind a proxy that adds its own line), and an entry
  with a port (`1.2.3.4:5678`, `[2001:db8::1]:443`) is read without it. `X-Real-IP` is used only when it is an IP
  literal. A non-empty CIDR list replaces the default; with none, the default is unchanged. The address is logged in
  its canonical form. Tests: `AccessLogTrustedProxyTest` (`theForwardedClientAddress`, one case per rule above,
  `theRightmostUntrustedEntryIsFoundAcrossAnExplicitProxyChain`, `anExplicitTrustedProxyListReplacesThePrivateRangeDefault`,
  `noPeerAddressIsLoggedAsADash`).

## BUG-20261213-04 — Access log: a forwarded user, or a C1 control, could forge fields of its log line

- **Date**: 2026-12-13
- **Status**: FIXED
- **Module**: `chappe-api` (`Filter.accessLog`)
- **Symptom**: the address and user fields are written without quotes, and the escaping left spaces and every character
  above `0x7F` as they came. From a trusted peer, `X-Forwarded-User: alice [01/Jan/2000:00:00:00 +0000] "GET /admin
  HTTP/1.1" 200 1 1ms` gave a line whose first fields read as a request to `/admin` at another date; a `U+0085` (NEL)
  or `U+2028` in the user or the path ends the line for a reader that splits on them.
- **Minimal repro**: `Filter.accessLog(lines::add)`, a request from `127.0.0.1` with the user above: the line does not
  match `^\S+ - \S+ \[date\] "..." status size Nms$`.
- **Cause**: `logSafe` escaped only quotes, backslashes, C0 controls and DEL, and the same escaping served the quoted
  request field and the unquoted address and user fields.
- **Fix**: every character outside printable ASCII is escaped as `\uXXXX` in every field, and the space too in the
  address and user fields, so each stays one field. Tests: `AccessLogTrustedProxyTest`
  (`aForwardedUserCannotForgeTheFieldsOfItsLine`, `c1ControlsAndLineSeparatorsInThePathAreEscaped`).

## BUG-20261213-06 — gRPC client: a server that stops reading blocked its writes for ever, and `close()` with them

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-grpc-client-bounds`
- **Module**: `chappe-grpc-client` (`ClientConnection`, `GrpcClient.Builder`)
- **Symptom**: a server (or a host on the path of an `http://` target) that completes the HTTP/2 preface, then
  stops reading while it keeps the connection open, lets the client's socket buffers fill. The next write blocks
  without limit while it holds the frame writer's lock: a large request, or the reader thread's `PING` or `SETTINGS`
  acknowledgement. Every later call then parks its sending thread on `openLock`, which it took without limit; the
  caller gets `DEADLINE_EXCEEDED` at its deadline, but the thread and its request stay behind, and the connection
  still takes new calls, so each call leaks one more. `GrpcClient.close()` blocked too: it writes `GOAWAY` first,
  behind the same lock, and never reached the socket.
- **Minimal repro**: `GrpcClientStalledServerTest`: a scripted server opens its windows to 2^31-1, then never reads;
  a call of a 32 MiB message waited out its deadline, and `close()` never returned (thread dump: `close()` parked in
  `Http2FrameWriter.writeGoaway`).
- **Cause**: the client built its frame writer without a write timeout, unlike Chappe's server; `openLock` was taken
  with `lock()`; `close()` wrote `GOAWAY` before it closed anything.
- **Fix**: `GrpcClient.Builder.writeTimeout(Duration)`, 30 s by default as on the server: each blocking write of the
  frame writer is bounded by it, and past it the TCP socket is closed (the raw socket, so a TLS socket does not wait
  for the stalled write to send its close_notify). The stalled call, and every call of the connection, ends with
  `UNAVAILABLE`, and the next call opens a new connection. A call waits for `openLock` until its deadline at most, and
  a cancellation's `RST_STREAM` until the write timeout at most. `close()` waits for its `GOAWAY` one second at most
  (less if the write timeout is shorter), then closes the socket under the stalled write.

## BUG-20261213-07 — gRPC-Web client: a response body was buffered whole, without limit

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-grpc-client-bounds`
- **Module**: `chappe-api` (`client.GrpcWebClient`)
- **Symptom**: `GrpcWebClient` read the response with `BodyHandlers.ofByteArray()`: the whole body on the heap before
  any check, then a second copy in TEXT mode (Base64), and a third, message by message. A server that answers `200`
  with an endless or very large body made the application run out of memory.
- **Minimal repro**: `GrpcWebClientSelfLoopTest.aResponseBodyOverTheLimitEndsTheCallWithResourceExhausted`: a
  `grpcWeb` handler sends a 2 MiB message to a client limited to 1 MiB; the client read it all and returned `OK`.
- **Cause**: no limit on the response body, where `GrpcClient` has `maxResponseMessageSize`.
- **Fix**: `GrpcWebClient.Builder.maxResponseSize(int)`, 4 MiB by default (`DEFAULT_MAX_RESPONSE_SIZE`, the default
  largest message of gRPC implementations): the limit of the whole body, decoded from Base64 in TEXT mode. The body is
  read by a subscriber that stops at the limit and cancels the exchange; the call then returns a response of status
  `RESOURCE_EXHAUSTED` that names the limit, with no message.

## BUG-20261213-13 — A header filter turned a gRPC call into an empty `200`

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-api-leftovers`
- **Module**: `chappe-api` (`Filter.withHeaders`)
- **Symptom**: a `grpc(...)` or `grpcWeb(...)` route behind `Filter.addHeader` (or `addHeaderIf`, `addHeaderIfEnv`)
  never reached its handler over HTTP/2: the client got a `200` with no `content-type` and no body, and a gRPC client
  reported "the response is not gRPC".
- **Minimal repro**: `GrpcClientTest.a_call_behind_a_header_filter_still_reaches_its_handler`:
  `Router.builder().filter(Filter.addHeader("X-Frame-Options", "DENY")).grpc("/echo.EchoService/Echo", echo)`, then a
  unary call. `FilterUpgradeTest` checks the filtered response is the same `GrpcDispatch` / `GrpcWebDispatch`.
- **Cause**: the HTTP/2 transport dispatches a gRPC call only when the router answers a `GrpcDispatch` or
  `GrpcWebDispatch` (`instanceof`); `withHeaders` rebuilt it as an anonymous `Response` with status `200`, empty
  headers and an empty body, which the transport wrote as is.
- **Fix**: `withHeaders` returns a `GrpcDispatch` or `GrpcWebDispatch` unchanged, without the filter's header: the call
  writes its own response headers. `Filter.gzip` already left them alone (no `Content-Type`); a test now guards it.

## BUG-20261213-11 — A header filter turned a WebSocket or connection upgrade into a plain `101`

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-api-leftovers`
- **Module**: `chappe-api` (`Filter.addHeaderIf`, `Filter.gzip`, `Filter.withHeaders`)
- **Symptom**: a route behind `Filter.addHeader` (or `addHeaderIf`, `addHeaderIfEnv`) that answers a
  `WebSocketUpgrade` or a `ConnectionUpgrade` sent a `101` without its WebSocket handshake headers, and the connection
  then went on being read as HTTP: the client's frames were parsed as a request and the handler never got the
  connection. `Filter.gzip` rebuilt an upgrade the same way when it carried a compressible `Content-Type`.
- **Minimal repro**: `WebSocketBehindHeaderFilterTest`: `Router.builder().filter(Filter.addHeader("X-Frame-Options",
  "DENY")).webSocket("/echo", echo)`, handshake, then a text frame: no echo comes back. `FilterUpgradeTest` checks
  the type of the filtered response.
- **Cause**: the transport recognises an upgrade by its type (`instanceof WebSocketUpgrade` /
  `ConnectionUpgrade`); `withHeaders` rebuilt every response as an anonymous `Response` with the same status.
- **Fix**: `withHeaders` rebuilds an upgrade as an upgrade of the same type, with the new headers and the same
  handler (subprotocol and handshake request kept for a WebSocket); the upgrade's own header rules still apply, so a
  header Chappe writes itself on a WebSocket `101` is dropped. `gzip` leaves an upgrade as it is.

## BUG-20261213-10 — Static files: each class path lookup outside the index left a file or jar open

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-api-leftovers`
- **Module**: `chappe-api` (`StaticFileHandler.ClasspathSource.fileByUrl`)
- **Symptom**: a class path resource not listed in `META-INF/chappe-static-index.properties` is looked up through a
  `URLConnection` opened without cache to read its size and date. Each request left that connection's descriptor
  open: a jar connection without cache opens a `JarFile` of its own, a file connection opens the file as it
  connects, and both close only with the input stream they hand out, which the lookup never asked for. The
  descriptors went back only when the garbage collector ran, so a busy server could run out of them.
- **Minimal repro**: `StaticFileHandlerClasspathReleaseTest`: 20 `GET`s of a class path resource through a class
  loader whose connections count what they open: 20 streams (file-like connection) or 20 jar files (uncached jar
  connection) were still open afterwards.
- **Cause**: `fileByUrl` read the metadata from the connection and dropped it.
- **Fix**: the lookup releases its connection once the metadata are read: the jar file of an uncached jar connection
  is closed (a cached one, shared, never is), and the stream of any other connection that connected is closed. The
  body is still read through a connection of its own.

## BUG-20261213-09 — gRPC: a call past its deadline lost its status (gRPC-Web) and its stream id, so the client's late frames failed the connection

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-grpc-deadline-watchdog`
- **Module**: `chappe-http` (`GrpcCallRunner`, `Http2Connection`, `Http2Stream`)
- **Symptom**: a gRPC-Web call whose `grpc-timeout` expired was never ended on the wire: its client never got
  `DEADLINE_EXCEEDED`, nor an END_STREAM or a `RST_STREAM`. For gRPC and gRPC-Web alike, the server then forgot the
  stream: trailers the client sent on it afterwards (HEADERS on a stream id below the last one) were a connection
  error, and the server ended the whole connection with `GOAWAY(PROTOCOL_ERROR)`, every other call on it with it.
- **Minimal repro**: `Http2GrpcDeadlineTest`: a call with `grpc-timeout: 100m` whose handler waits for a message
  the client never sends; once it ends, the client sends DATA and trailers on that stream, then a new call.
- **Cause**: the deadline watchdog cancels the stream with `Http2Stream.cancel()`, the cancel of a peer's reset or of
  a lost connection. Every DATA write then fails at once, the gRPC-Web status included; and once the handler
  returned, the dispatch skipped both the reset of a failed response and the `RST_STREAM(NO_ERROR)` that stops a
  request body still open (CHAPPE-023), both meant for a stream the peer reset: the id was not remembered.
- **Fix**: the watchdog cancels with `Http2Stream.expire()`, a cancel for the deadline. The status DATA of such a
  stream goes out if both send windows hold it now; it never waits for them. Once the call ran, the connection
  ends the stream and remembers its id: `RST_STREAM(CANCEL)` when its status did not go out, `RST_STREAM(NO_ERROR)`
  when it did and the request is still open. Late DATA and trailers are then ignored.

## BUG-20261213-08 — gRPC: the deadline watchdog was interrupted while it could be writing the status

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-grpc-deadline-watchdog`
- **Module**: `chappe-http` (`GrpcCallRunner`)
- **Symptom**: once its handler was done, a call with a `grpc-timeout` interrupted its deadline watchdog, whatever
  that thread was doing. A watchdog that had just started to write the `DEADLINE_EXCEEDED` status (the handler woken
  by its cancel returns at once) could be interrupted during the write: an interruptible channel closes on an
  interrupt, and a failed header block write closes the transport, so the whole HTTP/2 connection ended, with every
  other call it carried.
- **Minimal repro**: `GrpcDeadlineWatchdogTest`: a call whose status write lasts past the end of its handler; the
  watchdog saw the interrupt during the write.
- **Cause**: `GrpcCallRunner.run` stopped the watchdog with `Thread.interrupt()` in its `finally` block, meant to
  wake it from its sleep, without knowing whether it was still sleeping.
- **Fix**: the watchdog waits on a latch the handler's end counts down, and is never interrupted. `run` then waits
  for the watchdog to end, so the connection ends the stream after the watchdog's status, never before.

## BUG-20261213-01 — A handler failure logged its raw path and a stack trace at WARNING, once per request

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-handler-failure-log`
- **Module**: `chappe-http` (`HttpConnection.dispatch`, `Http2Connection.invokeHandler`)
- **Symptom**: a handler that throws is answered `500` and was logged at `WARNING` as
  `The handler of GET <path> failed, answered 500` with its stack trace. The path was written as the client sent it:
  the bytes above `0x7F` it may hold (`0x9B` is the CSI of an 8-bit terminal) reached the log as they were, and a
  path of several kilobytes went whole into the line. A client that can make a handler fail (BUG-20261213-02, or any
  handler that fails on its input) wrote kilobytes of log per request of a few dozen bytes, pipelined over HTTP/1.1
  or on new HTTP/2 streams, with no limit.
- **Minimal repro**: `HandlerFailureLogTest` (chappe-tests): a route `/boom/{x}` that throws, requested with the
  path `/boom/` + `0x9B 2J 0xE9` + 1000 × `a`, over HTTP/1.1 and HTTP/2: the WARNING held the raw bytes, the whole
  path and the stack trace.
- **Cause**: the line concatenated `request.path()` unescaped and passed the exception to the WARNING.
- **Fix**: `HandlerFailureLog` writes one line at `WARNING`: the method, the path escaped (each character outside
  printable ASCII as `\xHH` or `\uHHHH`, the escaper of the frame loop line of BUG-20261210-33, now `LogText`) and
  cut after 256 characters, and the class of the failure with its message, escaped the same way and cut after 256
  characters (the message may quote the request; the operator still reads it). The stack trace goes to `DEBUG`, with
  the same line. The `WARNING` lines are rationed across the JVM: ten at once, then one per second; a failure past
  them is at `DEBUG` only, and the next `WARNING` line says how many were. Tests: `HandlerFailureLogTest` in
  chappe-http (escape, cut, ration) and in chappe-tests (both protocols).

## BUG-20261213-02 — A malformed percent escape in a routed path segment threw out of the router: 500 and a stack trace

- **Date**: 2026-12-13
- **Status**: FIXED on `fix/chappe-handler-failure-log`
- **Module**: `chappe-api` (`DefaultRouterBuilder.CompiledRouter`)
- **Symptom**: with a route `/users/{id}`, `GET /users/%zz` was answered `500` and logged as a handler failure, at
  `WARNING` with a stack trace (BUG-20261213-01), before any filter ran. A client forced it at will, per pipelined
  request or per HTTP/2 stream, and the connection stayed open for more.
- **Minimal repro**: `HandlerFailureLogTest` (chappe-tests): five pipelined `GET /users/%zz<n>` over HTTP/1.1, and
  the same on five HTTP/2 streams: each `500` and a WARNING with an `IllegalArgumentException` of `URLDecoder`.
- **Cause**: `matchSegments` decoded a captured segment with `URLDecoder.decode`, whose `IllegalArgumentException`
  on a malformed escape escaped `Router.handle`.
- **Fix**: a malformed escape in a captured segment is the client's error: the router answers `400 Bad Request`
  without running the handler, and logs nothing. Only the path segments a route captures are decoded; the others
  are compared as they are, as before.

## BUG-20261211-68 — HTTP/2: a malformed frame that arrives after the response ended gets no `PROTOCOL_ERROR`

- **Date**: 2026-12-11
- **Status**: OPEN
- **Module**: `chappe-http` (`Http2Connection`, stream states)
- **Symptom**: h2spec 2.6.0 fails now and then, one run in a few, on cases that send a request then a malformed frame
  on the same stream: 8.1/1, 8.1.2.6/1, 8.1.2.1/3 (trailers with a pseudo-header field). The server answers the
  request first, `HEADERS` with END_STREAM, before the malformed frame arrives; the stream, then closed on its side,
  gets no `RST_STREAM(PROTOCOL_ERROR)` and no `GOAWAY`, which h2spec expects. Run alone, each case passes.
- **Minimal repro**: `docker run --rm summerwind/h2spec:2.6.0 -h host.docker.internal -p <port> -o 3` against
  `chappe serve`, repeated: 145 of 146 most runs (3.5/2 is intended), 144 now and then. It happens on `main` too,
  before the response framing and graceful stop changes of BUG-20261211-55 to -67.
- **Cause (hypothesis)**: a handler that answers without reading the request body ends the stream on the server's
  side while the client still sends; a frame that then arrives on the half-closed (local) stream is checked less than
  one on an open stream, or the stream is gone from the map and the frame is ignored as on a closed stream
  (RFC 9113 §5.1).
- **Fix (proposed)**: keep checking a stream's frames for malformation until the peer's END_STREAM, whatever the
  server sent, and reset it with `PROTOCOL_ERROR`; or answer only once the request is whole when the body is unread.

## BUG-20261211-67 — HTTP/1.1: a kept-alive connection served requests while `stop()` waited for HTTP/2

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-core` (`ChappeServer.stop`), `chappe-http` (`HttpConnection.shutdownGracefully`)
- **Origin**: brought by BUG-20261211-65, never on `main`
- **Symptom**: `stop()` waits up to `shutdownGracePeriod` for the HTTP/2 streams in flight before it closes the
  sockets. Meanwhile, an HTTP/1.1 kept-alive connection went on serving the requests of its client, answered
  `Connection: keep-alive`, then was cut at the end of the wait. Before BUG-20261211-65 it was closed at once.
- **Minimal repro**: `Http2GracefulStopTest.stopServesNoNewHttp11RequestWhileHttp2StreamsComplete`: an HTTP/2
  stream held, `stop()`, then an idle HTTP/1.1 connection still open; a request on it was served `200`.
- **Cause**: `stop()` did not tell the HTTP/1.x connections it stops: only their sockets were known to it.
- **Fix**: `ChappeServer` keeps the running `HttpConnection`s and, before it waits for HTTP/2, calls
  `shutdownGracefully()` on each: a connection that waits for its next request closes at once, and the request in
  progress is answered with `Connection: close`. A connection that starts while the server stops is told at once. A
  request whose first bytes arrive just as its connection closes is not answered, as on any kept-alive connection a
  server closes.

## BUG-20261211-66 — HTTP/2: the payload of a frame of unknown type is copied before it is dropped

- **Date**: 2026-12-11
- **Status**: WON'T FIX (for now)
- **Module**: `chappe-http` (`Http2FrameReader.readUnknownFrame`, `Http2Frame.UnknownFrame`)
- **Symptom**: a frame of a type Chappe does not know (RFC 9113 §5.5: ignored) is read into a new `byte[]` of its
  payload length, wrapped in an `UnknownFrame`, then dropped by the connection. A peer that sends such frames makes
  the server allocate up to `MAX_FRAME_SIZE` (16 KiB) per frame for nothing.
- **Why not fixed**: `Http2Frame.UnknownFrame` is a public record of an exported package, and its `payload` is part of
  its contract: skipping the bytes would hand an empty payload, a change of the API for a gain that is small. Each
  such frame is bounded by `MAX_FRAME_SIZE` and counted against the budget of frames that serve no request
  (BUG-20261204-03), so the copy cannot grow without bound. To revisit with the next change of the frame API: a
  reader option that skips the payload, or an `UnknownFrame` that carries its length alone.

## BUG-20261211-65 — HTTP/2: `Server.stop()` cut the streams in flight with no `GOAWAY`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-core` (`ChappeServer.stop`), `chappe-http` (`Http2Connection.shutdownGracefully`,
  `Http2Deadlines.drain`)
- **Symptom**: `stop()` closed every client socket at once. An HTTP/2 client saw its connection end with no `GOAWAY`:
  its streams in flight were cut, and it could not tell which of its requests the server had processed, nor which it
  may retry (RFC 9113 §6.8). A handler about to answer lost its response.
- **Minimal repro**: `Http2GracefulStopTest`: a handler blocked on a latch, `stop()` on another thread; the client
  reads an end of stream, no `GOAWAY`.
- **Cause**: `stop()` had no step for HTTP/2: the connections were not known to the server, only their sockets.
- **Fix**: `ChappeServer` keeps the running `Http2Connection`s. After the listening socket closed, `stop()` asks each
  to end gracefully: `Http2Deadlines.drain()` serves no new stream and returns the last served, which a
  `GOAWAY(NO_ERROR)` names, written on a thread of its own (never before the server's `SETTINGS`). The frame loop
  goes on, since the streams in flight need the peer's frames; a later stream gets `RST_STREAM(REFUSED_STREAM)`. Once
  the `GOAWAY` is flushed and no stream is served (`Http2Deadlines.endWhenIdle()`), the idle deadline is due at once
  and the connection closes its channels: no second `GOAWAY`, no lingering close. A first version ended it as an idle
  connection, with a second identical `GOAWAY` and a lingering close that held `stop()` `LingeringClose.TIME` (2 s) on
  a client that keeps its socket open, the JDK `HttpClient` among them; the test bounds that stop to 1 s and checks
  the connection ends after the one `GOAWAY`. `stop()` waits for every connection to close, up to
  `shutdownGracePeriod`, then closes the sockets and interrupts the handlers left as before: it may take up to twice
  the grace period, and a stream that does not end on its own (Server-Sent Events, a handler that waits) holds it for
  the whole of the first. A second `stop()` meanwhile returns at once. `Http2ServerStopTest`, which checks the
  interrupt, uses a grace period of 1 s.

## BUG-20261211-64 — HTTP/2: a response to `HEAD`, or a `204` or `304` with a body, sent that body as DATA

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`Http2Connection.sendResponse`)
- **Origin**: noticed while fixing BUG-20261211-55
- **Symptom**: the router answers a `HEAD` with the `GET` handler of the path (RFC 9110 §9.3.2), whose response holds
  the body. Over HTTP/1.1 the writer drops it; over HTTP/2 every byte of it went out as DATA. A response that has no
  content (RFC 9110 §6.4.1) and carries DATA is malformed (RFC 9113 §8.1.1): a client may reset the stream, a proxy
  pass the bytes to the next response. A `204` or `304` built with a body did the same.
- **Minimal repro**: `Http2ResponseContentLengthUnitTest.aHeadSendsNoData` (10 bytes of DATA after the `HEAD`'s
  `HEADERS`), `aNotModifiedSendsNoDataAndKeepsItsContentLength`, `aNoContentSendsNeitherDataNorContentLength`.
- **Cause**: `sendResponse` decided to send DATA from the body length alone, not from the method or the status.
- **Fix**: no DATA for a response to `HEAD`, a `204` or a `304`. Its body of known length is not read; one of unknown
  length is still read to its end, discarded, before an empty DATA frame with END_STREAM: Foy's bridge hands such a
  body to Chappe for a `HEAD` over HTTP/2 and ties the end of its exchange to its read.

## BUG-20261211-62 — HTTP/1.1: a `Content-Length` of the application next to a body of unknown length was sent as is

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`HttpResponseWriter.Framing`, `HttpResponseWriter.copyBody`)
- **Origin**: left as is by BUG-20261210-143
- **Symptom**: on a connection that ends after the response (`Connection: close`, an HTTP/1.0 request, a failed body
  read), a body of unknown length goes out raw. A `Content-Length` the application set next to it was written as is,
  whatever the body held: a longer body left bytes that a client which had pipelined a request read as its response;
  a value that names no length (`abc`, `5, 6`) was sent too.
- **Minimal repro**: `HttpResponseWriterFramingTest.aContentLengthOfTheApplicationBoundsABodyOfUnknownLengthOnAClosingConnection`:
  `Content-Length: 5` and a stream of 10 bytes of unknown length, connection not kept: the 10 bytes went out.
- **Cause**: the length of the application was trusted, and the body copied to its end.
- **Fix**: enforce rather than drop, the safer of the two: dropped, the header would leave a body cut by a failing
  producer looking whole to the client. A value that is one decimal number (every line the same) now bounds the body:
  no byte past it is read nor sent. A body that ends short of it is answered `500` while no byte of the response
  left the write buffer, the whole response when it is small: the head and the part of the body are dropped. Once
  part of it went out, the write fails and the connection ends without lingering: the client sees a body short of
  its announced length. A value that names no length is dropped,
  and the end of the connection delimits the body. A kept-alive connection is unchanged: such a body goes chunked,
  the header dropped (BUG-20261210-143).

## BUG-20261211-63 — HTTP/1.1: a body whose stream held more or fewer bytes than its length was sent as it came

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`HttpResponseWriter.copyBody`, `writeFastPath`)
- **Origin**: noticed while fixing BUG-20261211-62
- **Symptom**: a body of known length (`Body.of(stream, length)`, or a `Body` of the application) goes out under
  `Content-Length` of that length, but its stream was copied to its end. A stream longer than the length sent the rest
  on a kept-alive connection, read by the client as the next response: a handler that proxies an upstream body under
  the upstream's length controls that "next response". A stream shorter than the length left the client waiting for
  the missing bytes, then reading the next response as their end.
- **Minimal repro**: `HttpResponseWriterFramingTest.aBodyIsSentNoFurtherThanItsLength`: `Body.of(stream of 10 bytes, 5)`
  wrote `Content-Length: 5` and the 10 bytes, on the fast path (`text/plain` alone) and the other; and
  `aBodyShortOfItsLengthIsNotSentWhileNothingLeftTheBuffer`: 5 bytes under a length of 10 went out with no failure.
- **Cause**: `writeBody` and `writeFastPath` read the stream until it ended. Only a file sent by `sendfile` was bounded
  by its length (BUG-20261204-08).
- **Fix**: no byte past the length is read nor sent. A stream that ends short of it, while no byte of the response
  left the write buffer, is answered `500 Internal Server Error` and the connection closes, as for an invalid head
  (`HttpConnectionFramingTest.aBodyShortOfItsLengthIsAnsweredWithAServerError`): a first version of this fix dropped
  the whole response, and the client got nothing. Once part of the response went out, the write fails with an
  `IOException` and the connection ends (`aBodyShortOfItsLengthFailsOncePartOfItWentOut`). No API change; a body that
  tells its length right is sent as before.

## BUG-20261211-61 — HTTP/1.1: a body read interrupted by the stop of the server was taken for a failure of the client

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`HttpConnection.bodyReadFailureStatus`)
- **Origin**: left over by BUG-20261210-147, which fixed it over HTTP/2 only
- **Symptom**: `Server.stop()` interrupts the handlers. Over HTTP/1.1 the interrupt closes the channel a body read
  waits on: the read throws a `ClosedByInterruptException`, which the connection took for the client's failure,
  answered `400` with a `DEBUG` line naming the client. Harmless on the wire (the channel is closed, the `400` never
  goes out), but the status and the log line named the wrong side.
- **Minimal repro**: `BodyReadFailureTest.aReadInterruptedByTheServerIsNotTheClients`: a fixed-length body read on an
  interrupted thread throws `ClosedByInterruptException`, classed `400`.
- **Cause**: every failed read that escaped the handler was answered `400`.
- **Fix**: a read failure that is a `ClosedByInterruptException`, or an `InterruptedIOException` other than a
  `SocketTimeoutException`, is answered `503 Service Unavailable` with the same `DEBUG` line, as over HTTP/2. A read
  past its deadline and a body cut short stay `400`. No API change.

## BUG-20261211-55 — HTTP/2: a `content-length` of the application is sent when it is not the length of the DATA

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`Http2Connection.sendResponse`, `ResponseLength`, `sendBody`)
- **Origin**: found in review of BUG-20261211-19, which fixed it over HTTP/1.1 only
- **Symptom**: over HTTP/2, a response with `Content-Length: 5` and a body of 10 bytes goes out with
  `content-length: 5` and 10 bytes of `DATA`. RFC 9113 §8.1.1 makes such a response malformed: a client (or a proxy
  that converts it to HTTP/1.1) may reset the stream, or cut or pass the body by the header.
- **Minimal repro**: an h2 request to a handler returning `Response.builder().header("Content-Length", "5")
  .body(Body.of(new byte[10]))`: the `HEADERS` frame holds `content-length: 5`, the `DATA` frames 10 bytes.
- **Cause**: the HTTP/2 response headers copy the application's `content-length` as they are; Chappe writes none of
  its own.
- **Fix**: as over HTTP/1.1 (BUG-20261211-19), the length of a body of known length replaces an application value that
  is another one or no number, and no DATA past it is sent; a body that ends short of it resets the stream. A body of
  unknown length is held to an application value that is one number: one that ends short of it, or holds a byte past
  it (read once the declared length is sent), resets the stream with `RST_STREAM(INTERNAL_ERROR)` (§8.1.1 makes the
  message malformed otherwise; `INTERNAL_ERROR`, as it is the server's fault); a value that is no number is dropped.
  `HEAD` and `304` keep the application's value, `204` loses it. Chappe still writes no `content-length` of its own.
  `Http2ResponseContentLengthUnitTest`. The parsing is shared with HTTP/1.1 (`internal.ContentLengths`).

## BUG-20261211-56 — HTTP/1.1: a body the application chunked itself was written unchecked on a kept-alive connection

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side` (mitigated: the connection ends after it)
- **Module**: `chappe-http` (`HttpResponseWriter.closeDelimitsAppCoding`, `HttpConnection.closeDelimits`)
- **Origin**: found in review of BUG-20261211-20
- **Symptom**: a handler that sets `Transfer-Encoding: chunked` frames its body itself, and Chappe writes the body as
  it is given. A body framed otherwise than it says, or holding bytes a client sent (an echo, a proxied upstream),
  ends where its framing says and leaves the rest on a kept-alive connection, read as the next response: a desync,
  or a response split by whoever controls the body.
- **Minimal repro**: `HttpConnectionFramingTest.aBodyTheApplicationChunkedItselfEndsTheConnection`: a body
  `0\r\n\r\nHTTP/1.1 200 OK…` under `Transfer-Encoding: chunked`, then a pipelined request: both were answered on the
  same connection.
- **Cause**: the connection was kept after any body whose last transfer coding is `chunked`, whoever framed it.
- **Fix**: any `Transfer-Encoding` of the application ends the connection after the response, with
  `Connection: close`; Chappe's own chunked encoding, for a body of unknown length without one, keeps it. The bytes
  of that one response still went out as the application gave them, so a client that pipelined a request could
  still read the rest of a misframed body as its answer. Since `fix/chappe-residuals`, a body whose last transfer
  coding is `chunked` is decoded as strictly as a request body (`ChunkedInputStream`) and framed again by Chappe
  (`HttpResponseWriter.writeAppChunked`): what follows its last chunk is never read nor sent, a framing that breaks
  fails the write and ends the connection without a last chunk, its trailers are written after Chappe's last chunk,
  its chunk extensions are dropped (`HttpResponseWriterFramingTest.aBodyTheApplicationChunkedEndsWithItsLastChunk`,
  `theTrailersOfABodyTheApplicationChunkedAreKept`, `aBodyTheApplicationChunkedBadlyIsCut`). A handler that frames
  correctly sends the same message. The connection still ends after it. A coding whose last is not `chunked`
  (`gzip`) is delimited by the end of the connection, which nothing in the body can forge.

## BUG-20261211-57 — HTTP/1.1: a `Transfer-Encoding` of the application is sent to an HTTP/1.0 client

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-residuals`
- **Module**: `chappe-http` (`HttpResponseWriter.Framing`, `HttpResponseWriter.writeAppChunked`)
- **Origin**: found in review of BUG-20261211-20
- **Symptom**: a handler that sets `Transfer-Encoding` (`chunked`, `gzip`) answers an HTTP/1.0 request with that
  field. A server must not send `Transfer-Encoding` to a request of HTTP/1.0 (RFC 9112 §6.1): such a client does not
  decode it, and reads the chunk sizes and the coded bytes as the body. Chappe's own chunking already skips HTTP/1.0
  (BUG-20261210-72); the connection ends after it since BUG-20261211-20 and -56.
- **Minimal repro**: `GET / HTTP/1.0` to a handler returning `Transfer-Encoding: chunked` and the body
  `5\r\nhello\r\n0\r\n\r\n`: the response holds the field, and the client reads the 15 bytes as the body.
- **Cause**: the writer copies the application's `Transfer-Encoding` whatever the version of the request.
- **Fix**: the writer now knows the version of the request (`HttpResponseWriter.write` gains an overload taking the
  `HttpVersion`; the former one writes to an HTTP/1.1 request). To an HTTP/1.0 request the application's
  `Transfer-Encoding` is never written. A body whose only coding is `chunked` is decoded (as BUG-20261211-56 does over
  HTTP/1.1) and sent as it decodes, delimited by the end of the connection, its trailers dropped. Any other coding
  (`gzip`, `gzip, chunked`) can be neither named to the client nor undone: the response is refused before a byte is
  written, and the connection answers `500` (`HttpResponseWriterFramingTest.anHttp10Client…`,
  `HttpConnectionFramingTest.anHttp10ClientIsNeverSentATransferEncoding`). A `HEAD`, `204` or `304` answer simply
  loses the field. Dropping the field alone would have left the chunk framing in the body.

## BUG-20261211-54 — HTTP/1.1: a `204` and a `304` got `Content-Length: 0`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`HttpResponseWriter.write`)
- **Origin**: found in review of BUG-20261211-19
- **Symptom**: a `204` and a `304` without a `Content-Length` of the application went out with `Content-Length: 0`,
  the length of their empty body. A server must not send one in a `204`, and in a `304` only the length of the
  representation a `200` would send (RFC 9110 §8.6): the `304` of a 3,300-byte file said `0`, which a cache may
  take to update its stored response. A `204` with a `Content-Length` of the application kept it as well.
- **Minimal repro**: `HttpResponseWriterFramingTest.aNoContentOrANotModifiedGetsNoContentLengthOfItsOwn`.
- **Cause**: Chappe wrote its own `Content-Length` for any body of known length, an empty one included.
- **Fix**: no `Content-Length` of Chappe's on a `204` or a `304`; one of the application is dropped on a `204` and
  kept on a `304`. Nor on a `HEAD` answered with an empty body and no `Content-Length` of the application, which got
  `0` as well, though a `GET` gets a body Chappe cannot know the length of
  (`HttpResponseWriterFramingTest.aHeadWithNoBodyGetsNoContentLengthOfItsOwn`); a `HEAD` answered with a body still
  gets its length, and one with a `Content-Length` of the application keeps it.

## BUG-20261211-52 — Static files: behind `Filter.gzip()`, the `304` of a sidecar got a weak `ETag`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-api` (`StaticFileHandler.serveEncoded`, `Filter.gzip`)
- **Origin**: found in review of BUG-20261211-17 and -18
- **Symptom**: a client that accepts `br, gzip` gets `app.js.br` with a strong `ETag` `"…-br"` and
  `Content-Encoding: br`; revalidating it (by `If-Modified-Since` or by its tag) behind `Filter.gzip()`, it got a
  `304` tagged `W/"…-br"`: another validator than the stored response's, which a cache cannot match with it
  (RFC 9111 §4.3.4).
- **Minimal repro**: `StaticFileHandlerNotModifiedTest.behindTheGzipFilterTheNotModifiedOfASidecarKeepsItsETag`.
- **Cause**: the `304` of a sidecar had no `Content-Encoding`, so the filter took it for the `304` of a `200` it would
  have compressed itself, and weakened its tag.
- **Fix**: the `304` of a sidecar keeps `Content-Encoding`, metadata that guides the update of the stored response
  (RFC 9110 §15.4.5); the filter leaves a coded response alone.

## BUG-20261211-53 — Static files: the `ETag` of a sidecar could stay the same for other bytes

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-api` (`StaticFileHandler.sidecarEtag`)
- **Origin**: found in review of BUG-20261211-18
- **Symptom**: the tag of a sidecar was made of its modification time, its size and its coding. A jar built with a
  fixed `project.build.outputTimestamp` gives every entry the same time each release (truncated to the second), and a
  compressed file often keeps its size: a client revalidating by tag got `304` for its stale copy after an upgrade.
- **Minimal repro**: `StaticFileHandlerNotModifiedTest.theETagOfASidecarNamesItsBytes`: two sidecars of the same size
  and time, other bytes, each served by a new handler: same tag.
- **Cause**: a tag of a file that is never read.
- **Fix**: a sidecar of at most 1 MiB (`MAX_HASHED_SIDECAR_BYTES`) is tagged by a hash of its bytes and its coding,
  as a cached file is: the first 8 bytes of their SHA-256, in 16 hex digits, for a sidecar and a cached file alike
  (both used a weaker digest, which a security review flags whatever it serves; a cached file's tag changes once with
  it). Its bytes are read once per size and time it shows, a buffer at a time, by one request: those that ask at the
  same time wait for that tag (`ConcurrentHashMap.compute`). The tag is kept under the file found (its real path, or
  its resource name), not the spelling of the request, at most 10,000 per handler.
  A first version hashed every sidecar, whatever its size, and hashed again at each request once 10,000 tags were kept,
  or for each spelling of a path on a case-insensitive disk: a `HEAD` of a 256 MiB sidecar read and hashed the whole
  file each time (340 ms of a core for a request of 80 bytes). Now a larger sidecar, one that cannot be read, and any
  sidecar past the tags kept are tagged by their time, size and coding, as before, without a byte read
  (`StaticFileHandlerSidecarTagTest`). Left as is: those keep the tag across a rewrite of the same size within the
  same second, and so does a hashed sidecar within one handler's life; a request with `If-Modified-Since` alone is
  still decided by the time, which a jar of a fixed `outputTimestamp` does not change. Both hold for every file served
  from its source, not only sidecars.

## BUG-20261211-51 — HTTP/2: the budget of unknown frames cut a client that sends a `PRIORITY_UPDATE` per request

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`Http2Connection.handleOtherFrame`)
- **Origin**: regression of BUG-20261211-12, found in review of that fix
- **Symptom**: a client of RFC 9218 (extensible priorities) sends a `PRIORITY_UPDATE` (type `0x10`, unknown to
  Chappe) with each request. Since unknown frames count against the budget of frames that serve no request (1,000,
  refilled at 100 per second), 1,500 such requests in one burst ended in `GOAWAY(ENHANCE_YOUR_CALM)` after about
  1,000 were served; before, all were served.
- **Minimal repro**: `Http2UnknownFrameUnitTest.aPriorityUpdateWithEachRequestIsServedPastTheBudget`: 1,500 pairs of
  `PRIORITY_UPDATE` and `HEADERS`.
- **Cause**: every unknown frame took a token, whatever the streams the peer opened.
- **Fix**: each stream the peer opens and the server serves gives back one unknown frame, as `DATA` written does for
  a `PING`; at most `MAX_CONCURRENT_STREAMS` are held. A flood of unknown frames without streams, or of more than one
  per stream, still exhausts the budget
  (`moreThanOneFrameOfAnUnknownTypePerRequestStillEndsTheConnection`, `aFloodOfFramesOfAnUnknownTypeEndsTheConnection`).

## BUG-20261211-19 — HTTP/1.1: a `Content-Length` of the application that was not the body length was sent as is

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`HttpResponseWriter.write`)
- **Origin**: noticed while reviewing the framing fix (BUG-20261210-143); reproduced in a unit test
- **Symptom**: a response with `Content-Length: 5` and a body of known length 10 went out with that header and the
  10 bytes: on a kept-alive connection the client read the last 5 bytes as the start of the next response. A
  header larger than the body kept the client waiting for bytes that never came; one that is not a number was sent too.
- **Minimal repro**: `HttpResponseWriterFramingTest.aContentLengthOfTheApplicationThatIsNotTheBodyLengthIsReplaced`:
  `Content-Length: 5`, `20` or `abc` with a body of 10 bytes: the head carries the application's value.
- **Cause**: `putFraming` wrote Chappe's `Content-Length` only when the application set none, and `putHeaders`
  copied the application's whatever its value.
- **Fix**: the body length wins. When the body has a known length and goes on the wire, a `Content-Length` of the
  application with another value (or not a number) is dropped and Chappe writes the length of the body. Refusing the
  response was the other choice: it turns a wrong header into a `500` for a body that can be sent whole, and a
  servlet container (Foy) that miscounts would fail its requests. A response with no body on the wire (`HEAD`,
  `204`, `304`) keeps the application's value, which names the body a `GET` would get. Migration note in
  `migration.adoc`.

## BUG-20261211-20 — HTTP/1.1: a transfer coding of the application other than `chunked` kept the connection open

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`HttpConnection.closeDelimits`, `HttpResponseWriter.closeDelimitsAppCoding`)
- **Origin**: noticed while reviewing the framing fix (BUG-20261210-143); reproduced in a unit test
- **Symptom**: a response with `Transfer-Encoding: gzip` (a list whose last coding is not `chunked`) is delimited by
  the end of the connection alone (RFC 9112 §6.3), but the connection stayed open with `Connection: keep-alive`: the
  client waited for the end of the body until a timeout, and a request pipelined after it was served on a stream the
  client could not split.
- **Minimal repro**: `HttpConnectionFramingTest.aTransferCodingOfTheApplicationThatIsNotChunkedEndsTheConnection`:
  two pipelined HTTP/1.1 requests, the first answered with `Transfer-Encoding: gzip`: both are answered, the first
  with `Connection: keep-alive`.
- **Cause**: the keep-alive decision only knew the body of unknown length to an HTTP/1.0 request (BUG-20261210-72).
- **Fix**: `closeDelimits` also ends the connection after a response with a body on the wire whose last transfer
  coding is not `chunked`: the response carries `Connection: close` and the connection closes, lingering, after it.
  Since BUG-20261211-56, any `Transfer-Encoding` of the application does, `chunked` included.

## BUG-20261211-16 — `StaticFileHandler`: the fallbacks of a path with a sidecar had no `Vary`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-api` (`StaticFileHandler.handle`, `serveCleanUrl`, `serveConfiguredFallback`)
- **Origin**: noticed while reviewing the `304` fix (BUG-20261210-142); reproduced in a unit test
- **Symptom**: with `preferPrecompressed(true)`, a path whose only file is a sidecar (`app.js.br`) is answered with
  the sidecar when the client accepts `br`, and with the SPA fallback, a clean URL, the 404 page or a bare `404`
  when it does not. Those answers carried no `Vary: Accept-Encoding`: a shared cache could keep `index.html` as the
  answer of `/app.js` and serve it to every client, those that accept `br` included.
- **Minimal repro**: `StaticFileHandlerNotModifiedTest.theFallbacksOfAPathThatMayBeServedPrecompressedVaryOnAcceptEncoding`:
  `GET /app.js` with only `app.js.br` and an SPA fallback: `200` without `Vary`.
- **Cause**: only the file path itself passed `mayServePrecompressed(relative)` on; the fallbacks were served with
  `varies` set to `false`.
- **Fix**: `handle` computes `mayServePrecompressed(relative)` once and passes it to every answer of the path: the
  file, the clean URL, the SPA fallback, the 404 page and the bare `404`.

## BUG-20261211-17 — `Filter.gzip()`: the `304` of a compressed answer kept its strong `ETag` and had no `Vary`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-api` (`Filter.gzip`)
- **Origin**: noticed while reviewing the `304` fix (BUG-20261210-142); reproduced in a unit test
- **Symptom**: behind `Filter.gzip()`, a compressed `200` carries `W/"tag"` and `Vary: Accept-Encoding`, but the
  `304` that revalidates it went through the filter untouched: strong `"tag"` and no `Vary`. A cache that updates
  its stored response from a `304` (RFC 9111 §4.3.4) could not match the two, and RFC 9110 §15.4.5 asks the `304` to
  carry the `ETag` and `Vary` of the `200`.
- **Minimal repro**: `StaticFileHandlerNotModifiedTest.theNotModifiedOfACompressedResponseCarriesItsWeakETagAndVary`:
  a cached 4 KiB text file behind the filter, revalidated with its weak tag: `304` with the strong tag.
- **Cause**: the filter only looked at responses it could compress; a `304` has no body.
- **Fix**: a `304` that stands for a compressed `200` gets the weak `ETag` and the `Vary` too. The filter tells by
  the client's `If-None-Match`, which gives back the weak form of the tag it got compressed; with no strong tag or no
  `If-None-Match` to tell, it adds them to any `304` whose `200` it could have compressed (gzip accepted, no
  `Content-Encoding`, no `no-transform`, a compressible or absent `Content-Type`). The `304` of a `200` below the
  threshold, revalidated with its strong tag, is left as it is.

## BUG-20261211-18 — `StaticFileHandler`: sidecars were not revalidated, and `If-Modified-Since` won over `If-None-Match`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-api` (`StaticFileHandler.serveEncoded`, `serveResource`, `serveCached`)
- **Origin**: noticed while reviewing the `304` fix (BUG-20261210-142); reproduced in unit tests
- **Symptom**: a pre-compressed sidecar carried `Last-Modified` and no `ETag`, and ignored the conditional fields:
  every revalidation got the whole sidecar again. A file read from its source answered `304` to a request whose
  `If-None-Match` did not match, when its `If-Modified-Since` did: RFC 9110 §13.1.3 asks a server to ignore
  `If-Modified-Since` when the request has `If-None-Match`.
- **Minimal repro**: `StaticFileHandlerNotModifiedTest.aSidecarAnswersAConditionalRequest` (no `ETag` on the
  sidecar) and `ifModifiedSinceIsIgnoredWithIfNoneMatch` (`304` for `If-None-Match: "stale"` and a matching date).
- **Cause**: `serveEncoded` never looked at the request; `serveResource` read `If-Modified-Since` alone.
- **Fix**: one rule, `StaticFileHandler.notModified`, for the three ways a file is served: `If-None-Match` decides
  when the request has one (a file of no tag matches `*` alone), `If-Modified-Since` otherwise. A sidecar gets an
  `ETag` of its modification time, its size and its coding, as a web server tags a file it does not read, and its
  `304` carries that `ETag`, `Last-Modified`, `Cache-Control` and `Vary`.

## BUG-20261211-15 — HTTP/1.1: a malformed request line with an unknown method was answered `501`, the method echoed

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`HttpRequestParser`)
- **Origin**: noticed while running h2spec (case 3.5/2); reproduced in a unit test
- **Symptom**: a request line whose first word is not a method Chappe implements was answered
  `501 Not Implemented` with the body `Unknown method: <word>`, however malformed the rest of the line:
  `INVALID CONNECTION PREFACE` (no target of any form, no HTTP version) got `501 Unknown method: INVALID`. The method
  and an unsupported version (`Unsupported HTTP version: <version>`) were echoed in the error body.
- **Minimal repro**: `HttpRequestParserTest.refusesAMalformedRequestLineWithAnUnknownMethodWith400`:
  `BREW / HTTP/9.9` gets `501`; `anErrorOfTheRequestLineDoesNotEchoIt`: the message holds `BREW`.
- **Cause**: the method was resolved, and refused, at the first space, before the target and the version were read.
- **Fix**: an unknown method is kept as none (`null`) and refused with `501` once the version is read: a request line
  that is malformed past its method gets `400`, whatever the method. Neither error message echoes the method or the
  version. A valid request line with an unknown method still gets `501`.

## BUG-20261211-11 — HTTP/2: a `WINDOW_UPDATE` of increment 0 on a stream ended the connection

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`Http2Connection.handleWindowUpdate`)
- **Origin**: noticed while fixing the h2spec gaps (BUG-20261211-01 to -04); reproduced in a unit test
- **Symptom**: a `WINDOW_UPDATE` with an increment of 0 ended the connection with `GOAWAY(PROTOCOL_ERROR)` on any
  stream. RFC 9113 §6.9 makes it a stream error `PROTOCOL_ERROR` on a stream, and a connection error only on stream
  0, the connection's window: every other stream of the connection was lost with it.
- **Minimal repro**: `Http2ZeroWindowUpdateUnitTest`: `HEADERS` on stream 1 without `END_STREAM`, a `WINDOW_UPDATE`
  of 0 on stream 1, then a `GET` on stream 3: the connection ends with `GOAWAY(PROTOCOL_ERROR)` and stream 3 is not
  served.
- **Cause**: the zero increment was checked before the stream, with a single connection error for both cases.
- **Fix**: on stream 0 it stays a connection error. On a stream it is handled as a `PRIORITY` frame in error
  (`Http2Connection.streamErrorOfPeer`, which both now share): an open stream is reset with
  `RST_STREAM(PROTOCOL_ERROR)`, counted against the peer's reset budget; a closed one is answered with
  `RST_STREAM(PROTOCOL_ERROR)` and counted as a frame that serves no request; an idle one, on which `RST_STREAM` may
  not be sent (§5.1), ends the connection.

## BUG-20261211-12 — HTTP/2: frames of an unknown type were not counted

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`Http2Connection.handleOtherFrame`)
- **Origin**: noticed while reviewing the `PRIORITY` flood fix (BUG-20261210-141); reproduced in a unit test
- **Symptom**: a peer could send frames of an unknown type without end: each one cost the server a read and the
  allocation of its payload, and none counted against the budget of the frames that serve no request
  (BUG-20261204-03). 1,100 of them were read with no `GOAWAY`.
- **Minimal repro**: `Http2UnknownFrameUnitTest.aFloodOfFramesOfAnUnknownTypeEndsTheConnection`: 1,100 frames of
  type `0xFA` after the preface: no `GOAWAY`.
- **Cause**: `handleOtherFrame` dropped them, as RFC 9113 §4.1 asks, but without counting them.
- **Fix**: a frame of an unknown type takes a token from the control-frame bucket (1,000 refilled at 100 per second);
  it is still ignored otherwise, on any stream, so that the protocol can be extended (§4.1, §5.5). A peer past the
  budget ends with `GOAWAY(ENHANCE_YOUR_CALM)`.

## BUG-20261211-13 — HTTP/2: the `GOAWAY` of a deadline or of a closed connection window could be lost in a reset

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`Http2Connection.endOnDeadline`, `connectionWindowStalled`, `frameLoop`, `close`)
- **Origin**: left over by BUG-20261211-05, which made only the `GOAWAY` of a connection error linger; reproduced in
  `chappe-tests`
- **Symptom**: at the idle or frame deadline, or once the peer kept the connection window closed for `writeTimeout`,
  the server wrote its `GOAWAY` and closed the transport at once. Frames the client sent before it read the `GOAWAY`
  reached a closed socket; the TCP stack answered with a reset, which could destroy what the client had not read yet,
  the `GOAWAY` with it.
- **Minimal repro**: `Http2DeadlineGoawayLingerTest`: a client asks for 200,000 bytes with a stream window of 2^30
  and leaves the connection window closed, reads nothing for 1.5 s (`writeTimeout` 300 ms), sends 68 KiB of `PING`
  frames, then reads: `SocketException: Connection reset` instead of the `GOAWAY(ENHANCE_YOUR_CALM)`. The idle variant
  of the test passes on macOS before the fix too: the reset there did not drop the few bytes the client had not read.
- **Cause**: `endOnDeadline` and `connectionWindowStalled` run on a thread other than the frame loop's, which may be
  blocked in its read: they closed the transport to wake it, with no lingering close (RFC 9112 §9.6).
- **Fix**: after its `GOAWAY` that thread waits up to `LingeringClose.TIME` (2 s) for the frame loop to end, on the
  peer's next frame, which it no longer handles, or on the end of the peer's stream; the frame loop's `close()` then
  drains as for a connection error. A frame loop still blocked then is ended by the close of the transport, as
  before. The window stall does it on a virtual thread of its own, so the response that stalled still releases its
  body at once. Without a `GOAWAY` (an unbounded `writeTimeout`) the transport is closed at once, as before. The flag
  that ended the frame loop on the peer's `GOAWAY` of an error is no longer `goawaySent`, which now means only that
  the server's own `GOAWAY` went out, and decides the lingering close. Not changed: the frame loop still stops at a
  `GOAWAY` of the server. RFC 9113 §6.8 lets a server go on serving the streams up to the last stream id of a
  graceful `GOAWAY` (`NO_ERROR`), but the only such `GOAWAY` Chappe sends is the idle deadline's, sent while no
  stream is served: no stream in flight is left to complete.

## BUG-20261211-14 — `LingeringClose.drainTlsWith` dropped a second hook without a word

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-side`
- **Module**: `chappe-http` (`LingeringClose`, `SslHandler`)
- **Origin**: noticed while reviewing BUG-20261211-05; reproduced in a unit test
- **Symptom**: the hook that makes a lingering close go over TLS is set once, by `SslHandler`. A second, different
  hook was ignored with no error: the first stayed, and the caller believed its own in place.
- **Minimal repro**: `LingeringCloseTlsHookTest.aDifferentHookIsRefused`: `drainTlsWith` with a hook other than
  `SslHandler.TLS_LINGER` returns normally.
- **Cause**: `drainTlsWith` was a bare `compareAndSet(null, drain)` whose result was not looked at.
- **Fix**: a second, different hook throws `IllegalStateException`; the same hook again changes nothing. The hook of
  `SslHandler` is now a named constant, `TLS_LINGER`. No public API change: the package is exported to
  `io.vidocq.chappe.core` alone.

## BUG-20261211-05 — HTTP/2: the `GOAWAY` of a connection error could be lost in a reset

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2Connection.run`, `Http2Connection.close`, `LingeringClose`)
- **Origin**: noticed while reviewing the client `GOAWAY` fix (BUG-20261209-114); reproduced in `chappe-tests`
- **Symptom**: on a connection error the server wrote its `GOAWAY` and closed the socket at once. With frames of the
  client still unread in its receive buffer, which is the rule when the client sends on past the faulty frame, the
  close made the TCP stack answer with a reset, and the client's stack could drop the `GOAWAY` before the client read
  it: the client saw `Connection reset` and never learnt the error code nor the last stream served (RFC 9113 §6.8).
- **Minimal repro**: `Http2GoawayLingerTest.theGoawaySurvivesFramesTheServerNeverRead`: the preface, `SETTINGS`, a
  `RST_STREAM` on stream 0 (a connection error) and 68 KiB of `PING` frames in one write; 300 ms later the client
  reads, and gets `SocketException: Connection reset` instead of the `GOAWAY`.
- **Cause**: `Http2Connection.close` closed the channels without the lingering close HTTP/1.1 does (RFC 9112 §9.6,
  CHAPPE-014).
- **Fix**: once the frame loop ended on a connection error and its `GOAWAY` went out, `close` runs
  `LingeringClose.drainBeforeClose` before it closes the channels: over cleartext the socket is half-closed (a FIN
  follows the `GOAWAY`) and drained until the peer's end, 2 s or 1 MiB, whichever comes first; over TLS
  `close_notify` is sent first, as for HTTP/1.1. The streams are cancelled and the handlers left running charged
  before the drain, as before. `LingeringClose` moves to `io.vidocq.chappe.http.internal`, exported to
  `io.vidocq.chappe.core` alone, so the HTTP/2 package reaches it with no public API added; `SslHandler` hands it its
  TLS drain when its class is initialised. Over TLS the `close_notify` of the drain waits at most 100 ms for the write
  lock, as `SslHandler.close` does: a writer stalled on a peer that does not read held it without bound, and the drain
  is then skipped (`SslHandlerProgressTest.aLingeringCloseDoesNotWaitForAStalledWriter`). A `GOAWAY` sent at a
  deadline, or when the peer keeps the connection window closed, still closes at once: that peer is not reading, or
  not sending.

## BUG-20261211-06 — HTTP/2: a client with 100 streams in flight was refused the one it opened after another ended

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2Connection.handleHeaders`, `Http2Stream`, `Http2FrameWriter.writeData`)
- **Origin**: noticed while reviewing the client `GOAWAY` fix (BUG-20261209-114); reproduced in a unit test
- **Symptom**: a stream stops counting against `SETTINGS_MAX_CONCURRENT_STREAMS` once it is closed (RFC 9113
  §5.1.2): its request ended and the server sent `END_STREAM`. A client that keeps 100 streams in flight and opens one
  as soon as it reads the `END_STREAM` of another was sometimes refused it, `RST_STREAM(REFUSED_STREAM)`, and had to
  retry. Deterministic when the response body's `release()` takes time: every such stream is refused while it runs.
- **Minimal repro**: `Http2StreamSlotUnitTest`: 100 streams whose response body's `release()` blocks; once all 100
  `END_STREAM` are read, a 101st stream gets `RST_STREAM(REFUSED_STREAM)` instead of `200`.
- **Cause**: the connection counted the streams still in its map (`streams.size()`) and the handlers whose thread had
  not returned (`runningHandlers`). The handler's thread drops its stream from the map and gives its place back after
  it wrote `END_STREAM`: after the frame, the stream is dropped, its response body released (application code), then
  the place is given back. In between the client, which counts the stream closed, may open the next one.
- **Fix**: `END_STREAM` is recorded on the stream (`Http2Stream.endStreamSent`) under the frame writer's lock, before
  the frame is written: by `Http2FrameWriter.writeData` for a `DATA` frame, by the header block encoders of
  `Http2Connection` for `HEADERS` (responses, trailers, gRPC). The first such record moves the handler from the running
  handlers to the tail, the handlers still running after their stream closed, while the tail holds fewer than
  `SETTINGS_MAX_CONCURRENT_STREAMS` (`moveToTail`); past that the handler keeps its place among the running handlers
  until its thread ends. The end of the thread gives back whichever place it holds, once (`Http2Stream.Place`), and a
  connection that ends charges both to its peer's orphaned-handler ledger (BUG-20261204-02). Once the map holds
  `SETTINGS_MAX_CONCURRENT_STREAMS` streams, `openStreams` walks it and does not count a stream whose request ended
  and whose `END_STREAM` was sent: a half-closed (local) stream still counts, so does a gRPC stream until its
  trailers. A connection thus runs at most twice `SETTINGS_MAX_CONCURRENT_STREAMS` handlers, and its map holds at
  most three times as many streams. A handler still running after its stream was reset holds its place among the
  running handlers (BUG-20261203-19): a reset stream sent no `END_STREAM`. No API change.
- **Review**: the first version of the fix gave the place back on every `END_STREAM`, with no bound: 20 waves of 100
  streams whose response body's `release()` blocks started 2000 handlers on a connection whose limit is 100, and the
  ledger of BUG-20261204-02 did not see them
  (`Http2StreamSlotUnitTest.handlersThatRunOnAfterTheirStreamClosedAreBounded`: 200 served, 1800 refused).

## BUG-20261211-03 — HTTP/2: a request with an uppercase field name was answered `400` instead of reset

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2Connection.extractPseudoHeaders`)
- **Origin**: h2spec 2.6.0 run against `chappe serve` (case 8.1.2/1); reproduced in unit tests
- **Symptom**: a request with a field name that holds an uppercase letter, is empty or is not a token, or with a field
  value that holds NUL, CR, LF or another control, or starts or ends with SP or HTAB, is malformed (RFC 9113 §8.2.1),
  and a malformed request is a stream error `PROTOCOL_ERROR` (§8.1.1). Chappe answered it `400` on its stream, with
  `END_STREAM`, and never reset it; a client expecting the stream error waited for it.
- **Minimal repro**: `Http2RequestFieldsUnitTest.aFieldNameThatIsNotALowercaseTokenResetsTheStream` (`X-Upper`, among
  others): a `HEADERS` frame with `:status 400`, no `RST_STREAM`.
- **Cause**: BUG-20261209-118 checked the fields of the header section into a flag that made `applyPseudoHeaders`
  answer `400`, as for a host of no form; the malformed pseudo-header fields of BUG-20261210-32 already reset the
  stream, and so did the same fields among the trailers.
- **Fix**: a field that is not well-formed throws `MalformedRequestException` from `extractPseudoHeaders`, which
  resets the stream, `RST_STREAM(PROTOCOL_ERROR)`, as every other malformed request: no response, no handler, the
  connection goes on. A `host`, `:authority` or `:scheme` of no form, a `host` that contradicts `:authority`, and a
  `:path` of no form are still answered `400`. Visible: a client that read the `400` now sees its stream reset
  (migration page). No API change.

## BUG-20261211-04 — HTTP/2: a `PUSH_PROMISE` from a client was ignored

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2Connection.handleFrame`)
- **Origin**: h2spec 2.6.0 run against `chappe serve` (case 8.2/1); reproduced in unit tests
- **Symptom**: a client cannot push; a server treats the receipt of a `PUSH_PROMISE` frame as a connection error
  `PROTOCOL_ERROR` (RFC 9113 §8.4). Chappe read it as a frame of an unknown type and dropped it, its header block
  undecoded: the connection went on.
- **Minimal repro**: `Http2ClientPushPromiseUnitTest`: a `PUSH_PROMISE` on an open stream, an idle stream or stream 0;
  no `GOAWAY`.
- **Cause**: `Http2FrameReader` has no record for the type, which it reads as an `UnknownFrame`, and
  `Http2Connection` ignored every `UnknownFrame` (§4.1).
- **Fix**: `handleOtherFrame` ends the connection, `GOAWAY(PROTOCOL_ERROR)`, for an `UnknownFrame` of the
  `PUSH_PROMISE` type; any other unknown type is still ignored. The reader is unchanged, so the gRPC client, which
  reads with it, is too. No API change.

## BUG-20261211-02 — HTTP/2: a stream that depends on itself was not refused

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2FrameReader.skipPriorityFrame`, `Http2Connection.handlePriority`,
  `Http2Connection.handleHeaders`)
- **Origin**: h2spec 2.6.0 run against `chappe serve` (cases 5.3.1/1 and 5.3.1/2); reproduced in unit tests
- **Symptom**: a stream cannot depend on itself; a `HEADERS` frame (PRIORITY flag) or a `PRIORITY` frame that makes it
  do so is a stream error `PROTOCOL_ERROR` (RFC 9113 §5.3.1). The priority signal is deprecated and ignored (§5.3.2),
  and so was this rule: a `HEADERS` frame depending on itself was served `200`, a `PRIORITY` frame read and dropped.
- **Minimal repro**: `Http2PriorityFrameUnitTest.aHeadersFrameThatMakesItsStreamDependOnItselfResetsIt` (a `200`, no
  `RST_STREAM`) and the three `aPriorityFrameThatMakes...DependOnItself...` cases (no frame at all).
- **Cause**: the reader skipped a `PRIORITY` frame of 5 bytes without looking at it, and the connection never read
  the dependency a `HEADERS` frame carries.
- **Fix**: the reader keeps the stream error of the `PRIORITY` frame it skips, `FRAME_SIZE_ERROR` for a length other
  than 5 (BUG-20261210-42) or `PROTOCOL_ERROR` for a dependency on its own stream (`priorityError()`,
  `priorityStream()`, replacing `priorityFrameSizeErrorStream()`); `handlePriority` answers both alike: an open stream
  is reset as for any error of the peer, a closed one gets `RST_STREAM` counted as a frame that serves no request,
  one never opened ends the connection (`RST_STREAM` may not be sent on an idle stream, §6.4; §5.4.1). A `HEADERS`
  frame depending on its own stream resets the stream it opens, `RST_STREAM(PROTOCOL_ERROR)` counted as a frame that
  serves no request, or the stream it carries trailers for (the peer's reset budget), and its block is still decoded
  for the HPACK context. No API change.

## BUG-20261211-01 — HTTP/2: `RST_STREAM` on stream 0, and `RST_STREAM` or `WINDOW_UPDATE` on an idle stream, were ignored

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-h2spec`
- **Module**: `chappe-http` (`Http2Connection.handleRstStream`, `Http2Connection.handleWindowUpdate`)
- **Origin**: h2spec 2.6.0 run against `chappe serve` (cases 5.1/2, 5.1/3, 6.4/1, 6.4/2); reproduced in unit tests
- **Symptom**: a `RST_STREAM` on stream 0 must end the connection, `PROTOCOL_ERROR` (RFC 9113 §6.4), and so must a
  `RST_STREAM` or a `WINDOW_UPDATE` on a stream in the idle state (§5.1): one the client never opened, or an even one,
  which only a server could open. Chappe read each and dropped it; the connection went on.
- **Minimal repro**: `Http2IdleStreamFramesUnitTest`: a `RST_STREAM` on stream 0, 1, 2 or 3 of a new connection, or on
  stream 5 once stream 1 is served, or a `WINDOW_UPDATE` on stream 1 or 2; no `GOAWAY`.
- **Cause**: `handleRstStream` removed the stream from the map and did nothing when it was not there;
  `handleWindowUpdate` ignored a stream it did not know, for a closed stream and an idle one alike.
- **Fix**: both frames on an idle stream (`isIdle`: even, or past the last stream the peer opened), and a
  `RST_STREAM` on stream 0, end the connection, `GOAWAY(PROTOCOL_ERROR)`. On a closed stream they are still ignored:
  the peer may have sent them before it saw the stream end (§5.1). `discardData` uses the same `isIdle`. No API
  change.

## BUG-20261210-146 — The WebSocket ping limiter copied the HTTP/2 `PeerBudget`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-misc-leftovers` (refactor, no defect)
- **Module**: `chappe-http` (`PeerBudget`, `WebSocketConnection.takePing`)
- **Origin**: review of the WebSocket ping limit (BUG-20261210-73)
- **Symptom**: none on the wire. The pings of a WebSocket peer were limited by a generic cell rate algorithm of its
  own in `WebSocketConnection`, the same token bucket (1,000, refilled at 100 per second) as the package-private
  `h2.PeerBudget`: two copies to keep in step.
- **Fix**: `PeerBudget` moves to `io.vidocq.chappe.http.internal`, exported to `io.vidocq.chappe.core` alone, like
  `Causes` and `HostSyntax`; `Http2Connection` and `WebSocketConnection` both use it. No public API change, no change of
  behaviour: `WebSocketRefusalTest` (1,000 pings answered, a flood closed with `1008`) and `PeerBudgetTest` pass as
  they did.

## BUG-20261210-147 — HTTP/2: a body read interrupted by the stop of the server was taken for a failure of the client

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-misc-leftovers`
- **Module**: `chappe-http` (`Http2BodyInputStream.pollData`, `Http2Connection.clientBodyFailure`)
- **Origin**: review of the HTTP/2 conformance fixes (BUG-20261210-47); reproduced in a unit test
- **Symptom**: `Server.stop()` interrupts the handlers (BUG-20261209-113). A handler waiting for DATA failed with a
  plain `IOException("Interrupted while reading HTTP/2 body")`, which the stream recorded as the failure of its body
  read: the connection answered `400` and logged the client's failure at `DEBUG`. Harmless (the connection is ending),
  but the status and the log line named the wrong side.
- **Minimal repro**: `Http2BodyReadFailureTest.anInterruptedReadIsNotTheClients`: a read on an interrupted thread
  threw an `IOException`, and `clientBodyFailure` gave `400`.
- **Cause**: the interrupt was wrapped in an `IOException` that nothing told from a reset or a truncated body.
- **Fix**: the read throws an `InterruptedIOException` (cause: the `InterruptedException`), the interrupt kept, and
  `clientBodyFailure` answers it `503 Service Unavailable` with the same `DEBUG` line instead of `400`. A read past its
  timeout, a `SocketTimeoutException` (also an `InterruptedIOException`), stays `400`. No API change.
- **Not changed**: over HTTP/1.1 an interrupt closes the channel (`ClosedByInterruptException`), still recorded as a
  failed read and answered `400`, which the closed connection never sends (read in the code, not reproduced). Fixed
  since by BUG-20261211-61.

## BUG-20261210-143 — HTTP/1.1: a response could carry both `Content-Length` and `Transfer-Encoding`

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-misc-leftovers`
- **Module**: `chappe-http` (`HttpResponseWriter.putFraming`, `putHeaders`)
- **Origin**: review of the `Filter.gzip` fixes (BUG-20261210-4, -71); reproduced in a unit test
- **Symptom**: a body of unknown length with a `Content-Length` header set by the application went out on a
  keep-alive connection with `Transfer-Encoding: chunked` and that `Content-Length`; a body of known length with a
  `Transfer-Encoding` set by the application got Chappe's `Content-Length` next to it. RFC 9112 §6.2 forbids a sender
  both: a proxy that frames by one and a client by the other split the stream in different places (response
  desynchronisation). Foy dropped the header on its side for that reason.
- **Minimal repro**: `HttpResponseWriterFramingTest`: `Content-Length: 5` with `Body.of(stream, -1)` gives both fields
  on the wire; `Transfer-Encoding: chunked` with `Body.of(bytes)` gives both too.
- **Cause**: `putHeaders` wrote every header of the application before `putFraming` chose the framing, and
  `putFraming` tested each field alone.
- **Fix**: the framing is chosen first. When `Transfer-Encoding` goes out (Chappe's chunking or the application's), the
  application's `Content-Length` is not written, and Chappe writes none. A body of known length keeps the application's
  `Content-Length` as before. No API change.
- **Not changed**: an application `Content-Length` that differs from a known body length is still sent as is; a body
  of unknown length with an application `Content-Length` on a connection that closes after it (or to HTTP/1.0) is sent
  raw under that `Content-Length`, the end of the connection ending it. Fixed since by BUG-20261211-19 and BUG-20261211-62.

## BUG-20261210-142 — `StaticFileHandler`: a `304` had no `ETag`, `Cache-Control` nor `Vary`, and read one `If-None-Match` line

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-misc-leftovers`
- **Module**: `chappe-api` (`StaticFileHandler.serveCached`, `serveResource`)
- **Origin**: review of the `Filter.gzip` fixes (BUG-20261210-71); reproduced in a unit test
- **Symptom**: a `304 Not Modified` was `Response.of(NOT_MODIFIED)`, with none of the fields RFC 9110 §15.4.5 asks a
  `304` to carry from its `200`: no `ETag` for a cached file, no `Cache-Control`, so a cache could not refresh the
  freshness of what it stored. `If-None-Match` was read with `request.header(...)`, the first line alone: a client
  that sent its tags on two lines got the whole file again. With `preferPrecompressed(true)` the uncompressed answer
  of a path that may get a sidecar did not carry `Vary: Accept-Encoding`, nor did its `304`.
- **Minimal repro**: `StaticFileHandlerNotModifiedTest`: a cached file revalidated with its `ETag` gets a `304`
  without `ETag` nor `Cache-Control`; `If-None-Match: "other"` then `If-None-Match: <etag>` gets `200`.
- **Cause**: the conditional paths returned before the headers of the `200` were set.
- **Fix**: the `304` carries the `ETag` (cached file) or the `Last-Modified` (file from its source, its only
  validator), the `Cache-Control` and the `Vary` of its `200`, no `Content-Type` nor body. The `If-None-Match` lines are
  joined into one list. With `preferPrecompressed(true)`, every answer of a file path (not a folder, a clean URL or a
  fallback) carries `Vary: Accept-Encoding`. No API change.
- **Not changed**: a pre-compressed sidecar is still served without a validator nor conditional handling. Behind
  `Filter.gzip()`, a `304` (no `Content-Type`, no body) is not touched by the filter, so it carries the strong `ETag`
  where the compressed `200` carried it weak, and no `Vary`; `If-None-Match` still matches, the weak comparison.
  `serveResource` still evaluates `If-Modified-Since` when an `If-None-Match` is present (RFC 9110 §13.1.3 says to
  ignore it then); it has no `ETag` to compare.

## BUG-20261210-141 — HTTP/2: a flood of valid `PRIORITY` frames was not counted as frames that serve no request

- **Date**: 2026-12-11
- **Status**: FIXED on `fix/chappe-misc-leftovers`
- **Module**: `chappe-http` (`Http2Connection.handlePriority`)
- **Origin**: review of the HTTP/2 conformance fixes (BUG-20261210-41..43); reproduced in a unit test
- **Symptom**: a `PRIORITY` frame of 5 bytes, on any stream, idle ones included (RFC 9113 §6.3), was read and dropped
  without being counted: a peer could send them without end, each costing the server a read and a pass of the frame
  loop, where a `PING` or a `SETTINGS` past 1,000 then 100 per second ends the connection.
- **Minimal repro**: `Http2PriorityFrameUnitTest.priorityFramesPastTheBudgetOfFramesThatServeNoRequestEndTheConnection`:
  1,100 `PRIORITY` frames on idle streams; no `GOAWAY`.
- **Cause**: BUG-20261210-42 counted only the `PRIORITY` frame of a wrong length on a closed stream, which is answered
  with `RST_STREAM`.
- **Fix**: every valid `PRIORITY` frame takes one token of the control-frame budget (`CONTROL_FRAME_BURST`, 1,000
  refilled at 100 per second); past it, `GOAWAY(ENHANCE_YOUR_CALM)`. A client that sends a few to build its dependency
  tree (Firefox sends five at the start of a connection) is far below it. No API change.
- **Not changed**: unknown frame types are still read and dropped without being counted (§5.5 asks to ignore them).

## BUG-20261210-95 — gRPC-Web over HTTP/1.1: the buffered fallback had no message limit

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-streams-tls`
- **Module**: `chappe-api` (`GrpcWebBufferedCall`)
- **Origin**: review of the gRPC-Web fixes; reproduced in a unit test
- **Symptom**: over HTTP/1.1, `Router.grpcWeb` handed the handler a message of any size the request body could hold
  (`maxRequestSize`, 10 MiB by default), where HTTP/2 refuses one past 4 MiB with `RESOURCE_EXHAUSTED`. The other half
  of the report, a length with its high bit set read as a negative `int`, was already fixed by BUG-20261210-75.
- **Minimal repro**: `GrpcWebFailureMessageTest.aMessagePastTheLimitIsResourceExhausted`: a binary body holding one
  frame of 4 MiB + 1 byte; the handler got the message and the call ended `OK`.
- **Cause**: the fallback keeps its own framing helpers (it may not depend on `chappe-http`) and never copied the limit
  of `GrpcFrameReader`.
- **Fix**: a declared length past 4 MiB ends the call `RESOURCE_EXHAUSTED` (`gRPC message exceeds the max size of
  4194304 bytes`) before the handler sees the exception, whatever the handler does with it, and every later read fails
  the same way. The limit is checked before the truncation check, as over HTTP/2: a length of 2^31 or more now gives
  `RESOURCE_EXHAUSTED` instead of `INTERNAL` (`truncated gRPC payload`). No public API change.

## BUG-20261210-94 — HTTP/2: a frame could be queued after its request body was rejected as too large

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-streams-tls`
- **Module**: `chappe-http` (`Http2Stream.offerData`, `Http2Stream.rejectBody`)
- **Origin**: review of the HTTP/2 early `413` fix; reproduced in a unit test
- **Symptom**: when the response rejected a body past `maxRequestSize` between the two steps of the connection
  thread's limit check (`exceedsBodyLimit` and `passBodyLimit`, then the queueing of the frame), the frame that passed
  the limit was queued after the queue was cleared, and stayed in memory until the stream was dropped. The reader still
  failed with `RequestBodyTooLargeException`: only memory was affected.
- **Minimal repro**: `Http2StreamBodyQueueTest.aFrameOfferedAfterTheBodyWasRejectedIsDropped`: `passBodyLimit`, then
  `rejectBody`, then `offerData`; the frame's bytes stayed in the queue.
- **Cause**: the queueing did not look at the body phase, and the clear was not ordered with it.
- **Fix**: `offerData` drops the bytes of a rejected body, under a lock that `rejectBody` takes to clear the queue once
  the phase changed: a frame is either cleared with the queue or dropped. No public API change.

## BUG-20261210-93 — HTTP/2: two readers of one request body could lose bytes

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-streams-tls`
- **Module**: `chappe-http` (`Http2Stream.createBody`)
- **Origin**: review of the HTTP/2 body read fix; reproduced in a unit test
- **Symptom**: `request.body()` and the gRPC (or gRPC-Web) call the router hands a stream to each built a reader over
  the same DATA queue. A filter or a router step that read part of the body before the dispatch left the rest of the
  DATA buffer it had taken in its own reader: the gRPC call never saw those bytes, and read the next message from the
  middle of a frame.
- **Minimal repro**: `Http2StreamBodyQueueTest.aSecondReaderOfTheBodyReadsOnWhereTheFirstStopped`: DATA `ab` and `cd`,
  one byte read through a first body, then a second body reads `cd` instead of `bcd`.
- **Cause**: `createBody()` made a new `Http2BodyInputStream`, with its own current buffer, at each call.
- **Fix**: every body of a stream reads through one `Http2BodyInputStream`, created by the first `createBody()`: a
  later reader reads on from where the first stopped. No public API change.

## BUG-20261210-92 — HTTP/2: the number of queued DATA entries of a stream was not bounded

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-streams-tls`
- **Module**: `chappe-http` (`Http2Stream.offerData`, `Http2Stream.pollData`, `Http2Connection.handleData`)
- **Origin**: review of the HTTP/2 flow-control fixes; reproduced in a unit test
- **Symptom**: each DATA frame took one entry of its stream's body queue. The stream window bounds the bytes, not the
  entries: 1-byte DATA frames gave about 65,000 entries per unread stream (a node, a `ByteBuffer` and a `byte[]` each,
  roughly 6 MB), and about 650 MB over the streams of one connection.
- **Minimal repro**: `Http2StreamBodyQueueTest.oneByteFramesNobodyReadsTakeAFewEntries`: 65,535 one-byte frames
  offered, none read; 65,535 entries queued.
- **Cause**: `offerData` queued the buffer it was given, whatever its size.
- **Fix**: `offerData` copies the bytes, into the free room of the last buffer queued first while the reader has not
  taken it; a buffer opened while unread bytes are queued holds at least 4 KiB. The reader records each buffer it
  takes under the same lock before reading it, so the connection thread never appends to a buffer being read. A window
  of 1-byte frames nobody reads now takes 17 entries and 64 KiB of buffers. A stream whose reader keeps up gets a
  buffer of the frame's size, as before. `offerData` now copies what it is given (it kept the buffer); no signature
  change.

## BUG-20261210-91 — TLS: the engine's own writes after the handshake had no write timeout

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-streams-tls`
- **Module**: `chappe-http` (`SslHandler.handlePostUnwrap`, `SslHandler.handshakeWrap`)
- **Origin**: review of the TLS fixes; reproduced in a unit test with a scripted engine
- **Symptom**: the answer to a post-handshake message (a TLS 1.3 KeyUpdate) and the handshake's flights were written
  with a plain blocking `channel.write`. A client that floods KeyUpdate requests and never reads fills the socket's
  send buffer: the reading thread then blocks in that write for ever, holding the write lock, so every writer of the
  connection waits behind it; only a read deadline that closes the socket could end it. The handshake was bounded only
  by its total deadline, when one was given.
- **Minimal repro**: `SslHandlerProgressTest.aPostHandshakeWriteToAPeerThatDoesNotReadIsBounded` and
  `aHandshakeWriteToAPeerThatDoesNotReadIsBounded`: an engine that keeps asking for a wrap, a client that does not
  read; the read (or the handshake) never ended.
- **Cause**: only the close path (`close_notify`, the alert of a rejected handshake) used `BoundedWrites`.
- **Fix**: every record the engine produces on its own (the handshake's flights, the answer to a post-handshake
  message, the `close_notify`, the alert) is written by `writeEngineRecords`, each write bounded by `writeTimeout`, or
  by 2 s when it is zero or negative, as the close already was. At the deadline the socket is closed and the read or
  the handshake fails with an `IOException`. No public API change.

## BUG-20261210-85 — Cleartext: the protocol sniff could wait up to six times `idleTimeout`

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-connection-cap`
- **Module**: `chappe-core` (`ChappeServer.handleConnection`)
- **Origin**: review of the connection bounds
- **Symptom**: to tell HTTP/2 prior knowledge (`PRI * `) from HTTP/1.1, a cleartext connection reads up to six
  bytes. Each read was bounded by `idleTimeout` on its own, so a client sending `P`, `R`, `I`, ... one byte just
  under `idleTimeout` apart held the connection about six times `idleTimeout` before any request.
- **Minimal repro**: `ProtocolSniffBoundTest`: `idleTimeout` of 400 ms, one prefix byte every 300 ms; the server
  waited for all six bytes.
- **Cause**: a new `idleTimeout` per read.
- **Fix**: one deadline from the first read; each later read gets what is left (`sniffTimeLeft`), and nothing left
  closes the connection. No API change.

## BUG-20261210-84 — HTTP/2: a gRPC call could wait for its client without any bound

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-connection-cap`
- **Module**: `chappe-api` (`ServerConfig`, `Server.Builder`), `chappe-http` (`Http2Stream`, `Http2BodyInputStream`,
  `Http2Connection`)
- **Origin**: review of the HTTP/2 stream bounds
- **Symptom**: a call routed to `Router.grpc`, or to `Router.grpcWeb` in binary mode, is exempt from `readTimeout`
  so that streaming calls may pause. Nothing else bounded it: a client could open a call, send no message, and
  hold the stream and its handler's thread for as long as the connection lived, 100 such calls per connection.
- **Minimal repro**: `Http2SlowPeerTest.aGrpcCallIdleBothWaysIsCut`: a handler that calls `receive()`, a client
  that sends the headers and nothing else; the call never ended.
- **Cause**: the exemption removed the only bound on the wait for DATA.
- **Fix**: `streamIdleTimeout` (default 5 minutes, `ServerConfig` component and `Server.Builder` default
  method): a gRPC read waiting for DATA is cut once no DATA frame went either way on the stream for that long; the
  handler's `receive()` throws `SocketTimeoutException`. When that failure escapes the handler, the call ends with
  `UNAVAILABLE` (`stream idle timeout`), which a client may retry, not `INTERNAL`, then the stream is reset with
  `RST_STREAM(CANCEL)`; said at `INFO`, at most once a minute (`aGrpcCallIdleBothWaysIsCut`,
  `aGrpcWebBinaryCallIdleBothWaysIsCut`). A call that sends while its client is silent is not cut; `PING` frames are
  not activity; a `grpc-timeout` deadline still applies. `Duration.ZERO` restores the old behaviour. In a Vidocq
  application: `vidocq.http.stream-idle-timeout`. Only the idle read's own failure, or one it causes, ends the call
  `UNAVAILABLE`; a handler that catches it and fails for another reason ends `INTERNAL` at `WARNING`
  (`aFailureOfTheHandlerAfterTheIdleCutIsTheApplicationsOwn`). With `writeTimeout` at zero, the status of the cut
  call does not wait for a closed send window, which would hold the handler's thread: the stream is reset instead
  (`anIdleGrpcWebCallWhoseWindowIsClosedIsResetWithoutWriteTimeout`).

## BUG-20261210-83 — HTTP/2: a request body sent a byte at a time held its stream without limit

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-connection-cap`
- **Module**: `chappe-http` (`Http2Stream.pollData`, `Http2BodyInputStream`)
- **Origin**: review of the HTTP/2 stream bounds
- **Symptom**: `readTimeout` bounded each wait for the next DATA frame. A client that sent a 1-byte DATA frame just
  under `readTimeout`, again and again, held the stream and the handler reading its body for as long as it liked.
- **Minimal repro**: `Http2SlowPeerTest.aBodySentAByteAtATimeIsCut`: `readTimeout` 400 ms, one byte every 50 ms;
  the handler's `readAllBytes()` never failed.
- **Cause**: the bound restarted with each frame, whatever its size.
- **Fix**: the body reader may wait `readTimeout` in all, the time it actually waits only, while the body brings
  it fewer than 1 KiB; each 1 KiB received gives it a whole `readTimeout` again. Past it the read throws
  `SocketTimeoutException`, answered `400`. No API change.

## BUG-20261210-82 — HTTP/2: a reader that opened its windows a byte at a time held a response without limit

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-connection-cap`
- **Module**: `chappe-http` (`Http2Connection.tryReserveSendWindow`, `Http2Stream`)
- **Origin**: review of the HTTP/2 stream bounds
- **Symptom**: a stream waiting for its send window got a new `writeTimeout` at each stream `WINDOW_UPDATE`, and
  the senders waiting for the connection window at each connection `WINDOW_UPDATE` (BUG-20261203-19). A client
  opening either window by one byte just under `writeTimeout` held the response, its thread and its body for as
  long as it liked. A client that set `SETTINGS_INITIAL_WINDOW_SIZE` to 0 also made every 1-byte send a frame.
- **Minimal repro**: `Http2SlowPeerTest.aReaderThatOpensItsStreamWindowAByteAtATimeIsCut` and
  `aReaderThatOpensTheConnectionWindowAByteAtATimeIsCut`: `writeTimeout` 400 ms, a 1-byte `WINDOW_UPDATE` every
  50 ms on the stream, or on the connection; the response was never cut.
- **Cause**: any window growth counted as progress.
- **Fix**: a stream may wait for its stream window `writeTimeout` in all while it sends fewer than 1 KiB; each 1 KiB
  sent, or each write of the application that went through without waiting for the window, starts a new wait; past
  it the stream is reset with `RST_STREAM(CANCEL)`. The waits for the connection window add up, while some sender
  waits, until 1 KiB was credited to it; past `writeTimeout` the connection ends with `GOAWAY(ENHANCE_YOUR_CALM)`. The
  threshold is fixed, not the peer-controlled send floor. What holds: a response written in writes of 1 KiB or more
  must get about 34 bytes a second at the default `writeTimeout`; one written in smaller writes, about two of its
  writes per `writeTimeout`, as a client that opens the window just enough for one write in two to go through
  without waiting starts a new wait each time (fixed since by BUG-20261216-20). A first version started a new wait at
  the end of every write, so 40 gRPC messages of 25 bytes, the window opened 25 bytes every 300 ms, were never cut
  with `writeTimeout` 400 ms (`smallWritesThatEachWaitForTheWindowAreCut`). Changed behaviour: two tests of `Http2StreamLimitsTest` that
  credited 100 and 500 bytes every 150 ms with `writeTimeout` 500 ms now credit 1 KiB. No API change.

## BUG-20261210-81 — Chappe had no limit on the connections it handles at once

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-connection-cap`
- **Module**: `chappe-api` (`ServerConfig`, `Server.Builder`), `chappe-core` (`AcceptLoop`, `ConnectionSlots`,
  `ChappeServer`)
- **Origin**: review of the connection bounds
- **Symptom**: the accept loop accepted every connection and gave each a virtual thread. A peer that kept its
  connections busy (a WebSocket answering pings, a gRPC call, a slow response) could open them until the server ran
  out of file descriptors or memory.
- **Minimal repro**: `ConnectionLimitTest.aClientPastTheLimitIsServedOnceAConnectionEnds` (needs the new setting).
- **Cause**: no count of the connections in use.
- **Fix**: `maxConnections` (default 10,000, `-1` for no limit, `0` and below `-1` refused; `ServerConfig`
  component and `Server.Builder` default method). At the limit the accept loop stops calling `accept()` until a
  connection ends, so new clients wait in the backlog, with one `WARNING` a minute at most. A connection takes its
  slot once accepted and gives it back in a `finally` on every path: setup failure, refused or failed dispatch, or
  the end of its task. Pausing was chosen over accept-and-close: a short burst past the limit is served late
  instead of failed, as Tomcat's `maxConnections` does. Foy's bridge uses the default; the Vidocq runtime reads
  `vidocq.http.max-connections`. The cap is a trade-off: a peer that keeps 10,000 connections alive (one keep-alive
  request a minute, a trickling HTTP/2 stream, a WebSocket without idle timeout) stops the server accepting others;
  a front proxy with a per-address limit is the answer to that.

## BUG-20261210-48 — HTTP/1.1: the `DEBUG` line of a failed body read carried the path and the exception message

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`HttpConnection.dispatch`)
- **Origin**: review of the HTTP/2 body read fix (BUG-20261210-47); read
- **Symptom**: the `DEBUG` lines of a malformed or failed request body read (BUG-20261205-85, BUG-20261209-120) wrote
  the request path and the exception message as received. The message of a chunk-size failure quotes a byte of the
  body as a character (`Invalid hex digit in chunk size: ` and the byte), a control byte included.
- **Minimal repro**: none end to end at `DEBUG`; read.
- **Cause**: the line was built from the request and the exception as they were.
- **Fix**: the lines name the method (an enum) and the class of the failure, nothing the client wrote. The cause
  walks moved to `io.vidocq.chappe.http.internal.Causes`, shared with HTTP/2. No public API change.

## BUG-20261210-47 — HTTP/2: a body read the client made fail was logged at `WARNING` with its stack trace

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2Connection.invokeHandler`, `Http2BodyInputStream`, `Http2Stream`)
- **Origin**: review of the HTTP/2 hardening batch; reproduced in an integration test
- **Symptom**: a handler whose body read failed, and let the failure escape, was logged at `WARNING` with the method,
  the path and a stack trace, then answered `500`. A client makes the read fail at will: it resets its stream mid-body,
  sends a body that does not add up to its `content-length` (BUG-20261210-34 resets the stream), stalls past
  `readTimeout`, or goes past `maxRequestSize`. One `WARNING` and one stack trace per request filled the logs.
- **Minimal repro**: `Http2BodyReadFailureLogTest` (chappe-tests): `content-length: 5`, then `abc` with `END_STREAM`,
  to a handler that wraps its failed read in an `UncheckedIOException`; the `WARNING` came, no `DEBUG` line. Red
  before the fix.
- **Cause**: HTTP/1.1 tells such a failure from the application's since BUG-20261209-120; HTTP/2 never did.
- **Fix**: the stream keeps the first `IOException` a read of its body threw. When that very exception escapes the
  handler, as is or as a cause, the request is answered `400` (`413` for a body past `maxRequestSize`), which a
  reset stream never receives, and one line goes to `DEBUG`: the stream id and the class of the failure, no stack
  trace, no value of the request. Any other failure stays a `500` with its `WARNING`. Every later read of that body
  throws the same first failure again: a handler that caught it, read again and let the second failure escape got a
  new exception, which went to `500` and `WARNING` (found in review; `Http2BodyReadFailureTest`, red before). HTTP/2
  only. No public API change.

## BUG-20261210-46 — HTTP/2: a `content-length` past `maxRequestSize` was not answered `413` up front

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2Connection.completeHeaders`)
- **Origin**: review of the HTTP/2 `content-length` fix (BUG-20261210-34); reproduced in a unit test
- **Symptom**: HTTP/1.1 answers `413` to a `Content-Length` past `maxRequestSize` before the handler runs. Over
  HTTP/2 the request reached the handler, which could start work on it, and was refused only once its DATA went past
  the cap (`413` or `RST_STREAM(CANCEL)`).
- **Minimal repro**: `Http2DeclaredLengthLimitUnitTest.aDeclaredLengthPastTheLimitIsAnswered413`: `200`, the handler
  ran. Red before the fix.
- **Cause**: the declared length was checked against the DATA received, never against the cap.
- **Fix**: a request whose declared length is past `maxRequestSize` is refused with `413` before the handler runs,
  through the path of the other refusals (`400`, `431`), which resets a body still arriving with
  `RST_STREAM(NO_ERROR)`. A request whose `content-type` starts with `application/grpc` is left to its route, which
  alone can exempt it from the cap (CHAPPE-025); the cap still meets its DATA when the route does not. A `400`
  refusal wins over the `413`. No public API change.

## BUG-20261210-45 — HTTP/2: a `CONNECT` request was reset as malformed, a request without `:scheme` was served

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2Connection` pseudo-headers)
- **Origin**: review of the HTTP/2 malformed request fix (BUG-20261210-32); reproduced in a unit test
- **Symptom**: RFC 9113 §8.5 makes a `CONNECT` carry `:method` and `:authority` alone, without `:scheme` nor
  `:path`. Chappe reset its stream with `RST_STREAM(PROTOCOL_ERROR)` for the missing `:path`, where HTTP/1.1 hands
  `CONNECT host:port` to the handler (a router answers `405` or `404`). A `CONNECT` with `:scheme` and `:path`,
  malformed, was served as any request. Any other request must carry `:scheme` (§8.3.1; h2spec 8.1.2.3 expects
  `RST_STREAM(PROTOCOL_ERROR)`); one without it was served (found in review).
- **Minimal repro**: `Http2AuthorityAndConnectUnitTest.aConnectReachesTheHandler` (reset, no handler),
  `aConnectWithAPathIsMalformed` and `aRequestWithoutSchemeIsMalformed` (served); red before the fix.
- **Cause**: `:path` was required of every method, `:scheme` of none.
- **Fix**: a `CONNECT` (case-sensitive) needs `:authority` and must carry neither `:scheme` nor `:path`, or its
  stream is reset with `PROTOCOL_ERROR`; its `:authority` is its target and must be `host:port`, or the request gets
  `400`, as the authority-form over HTTP/1.1. It then reaches the handler with `req.method()` `CONNECT`. Chappe does
  not tunnel: the handler answers it as any request. Any other request without `:scheme` resets its stream with
  `PROTOCOL_ERROR`; HTTP/2 clients (browsers, curl, `java.net.http`, gRPC) always send it. No public API change.

## BUG-20261210-44 — HTTP/2: an empty `:authority` or `host` was accepted

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2Connection` pseudo-headers)
- **Origin**: review of the HTTP/2 malformed request fix (BUG-20261210-32); reproduced in a unit test
- **Symptom**: RFC 9113 §8.3.1: when `:scheme` has a mandatory authority (`http`, `https`), `:authority` and `host`,
  if present, must not be empty. An empty one was served, and the handler read an empty `Host`.
- **Minimal repro**: `Http2AuthorityAndConnectUnitTest.anEmptyAuthorityOrHostIsRefused` (8 cases, `http`, `https`,
  `ftp`, `urn`, `:authority` or `host`): `200`. Red before the fix.
- **Cause**: `HostSyntax.isHost` accepts an empty value, as HTTP/1.1 needs (RFC 9110 §7.2).
- **Fix**: an empty `:authority` or `host` gets `400` on its stream. The rule follows the scheme the request is served
  over, the connection's (`http` or `https`, which `uri()` carries), not the declared `:scheme`: a first version
  checked the declared one, so `:scheme: ftp` with an empty `:authority`, or no `:scheme` at all (now malformed, see
  BUG-20261210-45), still reached the handler with an empty `Host` (found in review). A request without either field
  is still served: refusing it is what §8.3.1 asks too, but it may break clients that send none; left open. No public
  API change.

## BUG-20261210-43 — HTTP/2: a `PRIORITY` frame between `HEADERS` and `CONTINUATION` was skipped

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2Connection.frameLoop`)
- **Origin**: reading for BUG-20261210-41; reproduced in a unit test
- **Symptom**: RFC 9113 §6.10 makes any frame but the `CONTINUATION` of a pending header block a connection error
  `PROTOCOL_ERROR`. The reader returns `null` for a `PRIORITY` frame, and the frame loop skipped `null` before the
  check, so a `PRIORITY` frame inside a header block was ignored.
- **Minimal repro**: `Http2PriorityFrameUnitTest.aPriorityFrameInsideAHeaderBlockEndsTheConnection`: no `GOAWAY`. Red
  before the fix.
- **Cause**: the `CONTINUATION` check sat in `handleFrame`, which a skipped frame never reached.
- **Fix**: a skipped `PRIORITY` frame goes through the same check: `GOAWAY(PROTOCOL_ERROR)`. No public API change.

## BUG-20261210-42 — HTTP/2: a `PRIORITY` frame of a length other than 5 was skipped

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2FrameReader`, `Http2Connection`)
- **Origin**: review of the HTTP/2 frame size fix (BUG-20261210-31); reproduced in a unit test
- **Symptom**: RFC 9113 §6.3 makes a `PRIORITY` frame whose length is not 5 a stream error `FRAME_SIZE_ERROR`. Its
  bytes were skipped, whatever their number.
- **Minimal repro**: `Http2PriorityFrameUnitTest`: a frame of 4 bytes on an open stream, of 6 on a closed one, of 0 on
  an idle one; no reset, no `GOAWAY`. Red before the fix.
- **Cause**: the reader skipped the frame without looking at it.
- **Fix**: the reader still returns `null`, so `Http2Frame` keeps its permitted types (no source break for an
  exhaustive switch), and keeps the stream for `priorityFrameSizeErrorStream()`, package-private. The connection
  resets an open stream with `RST_STREAM(FRAME_SIZE_ERROR)`, counted against the peer's reset budget; answers a
  closed one with the same frame, counted as a frame that serves no request; and ends the connection with
  `GOAWAY(FRAME_SIZE_ERROR)` for a stream never opened, on which `RST_STREAM` may not be sent (§5.1), as §5.4.1
  allows. The gRPC client ignores the stream error, as before. No public API change.

## BUG-20261210-41 — HTTP/2: a `PRIORITY` frame on stream 0 was skipped

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-conformance`
- **Module**: `chappe-http` (`Http2FrameReader`)
- **Origin**: review of the HTTP/2 frame size fix (BUG-20261210-31); reproduced in a unit test
- **Symptom**: RFC 9113 §6.3 makes a `PRIORITY` frame on stream 0 a connection error `PROTOCOL_ERROR`; it was
  skipped.
- **Minimal repro**: `Http2PriorityFrameUnitTest.aPriorityFrameOnStreamZeroEndsTheConnection`: no `GOAWAY`. Red
  before the fix.
- **Cause**: the reader skipped the frame without looking at its stream.
- **Fix**: the reader throws `Http2ConnectionException(PROTOCOL_ERROR)`: the server answers `GOAWAY(PROTOCOL_ERROR)`,
  and the gRPC client, which reads with the same reader, ends its connection too. No public API change.

## BUG-20261210-78 — gRPC client: a stream WINDOW_UPDATE was not checked for a zero increment or an overflow

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-grpc-client` (`ClientConnection`)
- **Origin**: review; reproduced
- **Symptom**: `ClientConnection.onWindowUpdate` added a stream's increment to its send window with no check. A
  WINDOW_UPDATE of 0 on a stream (RFC 9113 §6.9: stream error `PROTOCOL_ERROR`) and one that takes the window past
  2^31-1 (§6.9.1: stream error `FLOW_CONTROL_ERROR`) were accepted; the call went on until its deadline. The
  connection-level checks were in place.
- **Minimal repro**: `GrpcClientProtocolTest.an_invalid_stream_window_update_resets_the_stream`: the server answers
  the request's HEADERS with `WINDOW_UPDATE(id, 0)` or `WINDOW_UPDATE(id, 2^31-1)`. Before the fix the call ended
  `DEADLINE_EXCEEDED` and the stream was reset with `CANCEL`.
- **Fix**: the call ends `INTERNAL`, and its stream is reset with `PROTOCOL_ERROR` or `FLOW_CONTROL_ERROR`. The window
  is a `long`, so the overflow did not wrap. No public API change.

## BUG-20261210-77 — gRPC client: the resolution of the host name was not bounded by `connectTimeout`

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-grpc-client` (`ClientConnection`, `SetupWatchdog`)
- **Origin**: review of BUG-20261210-5, where it was left open; reproduced with a resolver that does not answer
- **Symptom**: `ClientConnection.open` resolved the target's host name with `new InetSocketAddress(host, port)` on the
  caller's thread, under the client's opening lock. The setup watchdog closes the socket at the deadline, which does
  not end a resolution: a slow or unanswering DNS server held the caller, and the other calls up to their deadline,
  for as long as the system resolver's own timeouts.
- **Minimal repro**: `GrpcClientSetupTest.aResolutionThatDoesNotEndIsCutAtTheConnectTimeout`: `open` with a 300 ms
  timeout and a resolver that blocks hung until the test's 30 s timeout before the fix.
- **Fix**: the name is resolved on a virtual thread of its own; the caller waits for it until the deadline of the
  setup at most, then fails with `SocketTimeoutException` ("The resolution of ... took longer than the ... ms of the
  setup"), reported as `UNAVAILABLE` like any setup timeout. The resolution itself cannot be cut and ends on its own,
  bounded by the system resolver's own timeout. JDK 25 runs the native lookup under `Blocker`, and serialises the
  lookups of one host on a per-host lock: a resolving thread left behind by an attempt that timed out lasts only as
  long as that timeout, and the attempts that follow wait on the lock, each released at its own deadline. A
  failure of the resolver reaches the caller at once (a `RuntimeException` as it is, an `Error` as the cause of an
  `IOException`, so that the socket is closed as for any failed setup): the lookup is completed by
  `CompletableFuture.completeAsync`, which completes it with whatever its task throws, so a resolver that fails is
  never reported as a timeout at the deadline (`anErrorOfTheResolverReachesTheCallerAtOnce`). A package-private
  `ClientConnection.Resolver` lets the tests stand in for the resolver. No public API change.

## BUG-20261210-76 — gRPC: reading went on after a framing error that was not a size refusal

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-http` (`GrpcFrameReader`, `GrpcWebCallImpl`), `chappe-api` (`GrpcWebBufferedCall`)
- **Origin**: review; the first part reproduced, the second read then reproduced
- **Symptom**: only a message refused for its size made every later `receive()` fail. An invalid compression flag
  consumed one byte and threw `GrpcFrameException`: a handler that caught it and read again parsed the next bytes as
  a prefix, out of alignment. A truncated frame was followed by `null`, a clean end of stream. A gRPC-Web text body
  that is not base64 threw `IllegalArgumentException` from the constructor of `GrpcWebCallImpl`, which reset the
  stream instead of ending the call with a status. The HTTP/1.1 gRPC-Web call (`GrpcWebBufferedCall`) had the same
  two flaws.
- **Minimal repro**: `GrpcFrameReaderTest` (chappe-http): the body `02 00 00 00 00 00 ...` gave a `GrpcFrameException`,
  then an empty message; a text body `not base64 !` threw `IllegalArgumentException` from the constructor.
  `GrpcWebFailureMessageTest` (chappe-api): a handler that catches the refusal of a compressed frame and reads again,
  and a text body that is not base64.
- **Fix**: the first failure of a read, whatever it is, is kept, and every later read throws without reading: a new
  `GrpcMessageTooLargeException` or `GrpcFrameException` with the same message for a size refusal or a framing error,
  and for any other failure (the `EOFException` of a truncated frame, an I/O failure of the stream) a new
  `IOException` ("The gRPC message stream failed earlier: ...") whose cause is the first. A `GrpcFrameReader` keeps
  that state, so it serves one stream and is not reused for another. A text body that
  is not base64 reads as a `GrpcFrameException` ("gRPC-Web text body is not valid base64: ..."), so the call ends
  `INTERNAL` with that message, over HTTP/2 and HTTP/1.1. No public API change.

## BUG-20261210-75 — gRPC-Web over HTTP/1.1: a message length of 2^31 or more threw `IllegalArgumentException`

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-api` (`GrpcWebBufferedCall`)
- **Origin**: found while fixing BUG-20261210-76; reproduced
- **Symptom**: `GrpcWebBufferedCall.receive` read the four length bytes into an `int`: a length with its high bit set
  was negative, and `readNBytes` threw `IllegalArgumentException`, which the call reported as a failure of the
  application (`internal error`, logged at `WARNING`) instead of a request it could not read.
- **Minimal repro**: `GrpcWebFailureMessageTest.aLengthPastTheBodyIsATruncatedFrame`: the body `00 80 00 00 00`.
- **Fix**: the length is read as a `long`; one past what the in-memory body holds is a truncated frame (`truncated
  gRPC payload`). No public API change.

## BUG-20261210-74 — WebSocket: `onClose` reported 1005 after the server itself refused the peer

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-http` (`WebSocketConnection`)
- **Origin**: review; reproduced
- **Symptom**: when the connection refused what the peer sent (a message too big, `1009`; a protocol error, `1002`;
  invalid UTF-8, `1007`) or a handler failed (`1011`), it sent a Close frame with that code, then ended the session
  without waiting for the peer's Close, and the handler's `onClose` got `1005` (no status), as if the peer had closed
  without a code: an application could not tell the refusal from a close of the peer.
- **Minimal repro**: `WebSocketRefusalTest` (chappe-http): a frame header announcing 1 MiB + 1 byte gave `onClose`
  `1005`; a handler whose `onText` throws, `1005`.
- **Fix**: `onClose` reports the code and reason of the Close frame this side sent to refuse; `1006` when that frame
  could not be written. A Close of the peer that came first is still reported as it was. Foy does not pass that code
  on: its takeover (`foy-core` `WebSocketTakeover`) records the failure chappe reports to `onError` first, and its
  `onClose` then ends the session with 1006 and a reason (`protocol error: ...` or `callback failed: ...`), as
  Jakarta WebSocket 2.2 §2.1.5 asks when this side's container closed the connection; a Foy listener still hears
  1006 with that reason. No public API change.

## BUG-20261210-73 — WebSocket: the peer's pings were not rate limited

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-http` (`WebSocketConnection`)
- **Origin**: review; read, then reproduced
- **Symptom**: each Ping of the peer was answered with a Pong and a call of `onPing`, without limit: a peer could keep
  the connection's thread writing pongs, a few bytes of its own per Pong and handler call of the server.
- **Minimal repro**: `WebSocketRefusalTest.aPingFloodEndsTheSessionWith1008`: 20,000 empty pings in a row were all
  answered, and the session ended `1006` on the peer's end of stream.
- **Fix**: an allowance of 1,000 pings, refilled at 100 per second (the budget of HTTP/2 control frames); past it the
  session ends with a Close frame `1008` (`Too many pings`), `onError` gets the `WebSocketProtocolException` and
  `onClose` reports `1008`. A peer that pings within it, as browsers and keep-alive clients do, sees no change. No
  public API change.

## BUG-20261210-72 — HTTP/1.0 keep-alive requests got chunked bodies of unknown length

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-http` (`HttpConnection`, `HttpResponseWriter`)
- **Origin**: review of BUG-20261210-4, which fixed the gzip filter alone; reproduced
- **Symptom**: `HttpResponseWriter.putFraming` chunked every body of unknown length on a kept-alive connection,
  whatever the version of the request. HTTP/1.0 has no chunked encoding: an HTTP/1.0 client with `Connection:
  keep-alive` got `Transfer-Encoding: chunked`, read the chunk framing as body bytes, and the connection stayed open
  for a next request whose start it could not find.
- **Minimal repro**: `HttpConnectionFramingTest.aBodyOfUnknownLengthEndsAnHttp10KeptAliveConnection`: a handler
  answering `Body.of(InputStream)` to `GET / HTTP/1.0` with `Connection: keep-alive`, a second request pipelined
  after it. Before the fix: a chunked body and two responses.
- **Fix**: such a response is sent as it is, with `Connection: close`, and the end of the connection delimits it
  (RFC 9112 §6.3). A response without a body (HEAD, 204, 304) or with a length keeps the connection. No public API
  change.

## BUG-20261210-71 — `Filter.gzip()` kept a strong `ETag` and could add `Vary: Accept-Encoding` twice

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-misc-limits`
- **Module**: `chappe-api` (`Filter`, `StaticFileHandler`)
- **Origin**: review of BUG-20261210-4; reproduced
- **Symptom**: a compressed response kept the strong `ETag` of its uncompressed body: a cache could serve one
  representation for the other, or a range of one against the other's bytes (RFC 9110 §8.8.1). The filter added
  `Vary: Accept-Encoding` whatever the response already said, so a `Vary: Origin, Accept-Encoding` got a second
  `Accept-Encoding`.
- **Minimal repro**: `GzipBodyTest.aStrongETagOfACompressedAnswerIsMadeWeak` and `varyNamesAcceptEncodingOnce`.
- **Fix**: a strong `ETag` becomes weak (`W/"…"`), as nginx does; `Vary: Accept-Encoding` is added unless a `Vary` of
  the response names `Accept-Encoding` or `*`. `StaticFileHandler` now compares `If-None-Match` weakly, as RFC 9110
  §13.1.2 asks, so the weak tag a client got through the filter still revalidates a cached file (`304`), and so does
  a list of tags or `*`. No public API change.

## BUG-20261210-35 — `Host` accepted an empty host before a port, and sub-delims in a host name

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-requests`
- **Module**: `chappe-http` (`HostSyntax`)
- **Origin**: independent review of the HTTP/1.1 target fix; reproduced in a unit test
- **Symptom**: `HostSyntax.isHost` accepted `:80` (a port with no host) and a registered name holding RFC 3986
  sub-delims, `a,b`, `a;b`, `a=b`. RFC 9110 §7.2 gives `Host = uri-host [ ":" port ]` with a non-empty host for an
  HTTP URI; a `,` never appears in a real host name, and splits the value in a consumer that reads it as a list (a
  cache key, a log line, a redirect built from `getServerName()` or `getRequestURL()` in Foy): Host-header injection.
  The same check guards the HTTP/2 `:authority` and `host`, the `CONNECT` target and the authority of an
  absolute-form target.
- **Minimal repro**: `HostSyntaxTest.anEmptyHostWithAPortOrASubDelimIsNot` (15 values, all accepted);
  `HostAuthorityValidationTest` with `:80`, `a,b` and `a;b` over HTTP/1.1 and HTTP/2; red before the fix.
- **Cause**: the registered name followed RFC 3986 §3.2.2 to the letter (sub-delims, maybe empty).
- **Fix**: a registered name holds unreserved characters and percent-encodings only, as most servers require, and a
  host before a port is never empty. The whole value may still be empty (RFC 9110 §7.2). No change to
  `HttpConnection`, `RequestTargets` or `HttpRequestImpl`, which call it. No public API change.

## BUG-20261210-34 — HTTP/2: `content-length` was neither parsed nor compared with the DATA received

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-requests`
- **Module**: `chappe-http` (`Http2Connection`, `Http2Stream`)
- **Origin**: reading for the HTTP/1.1 framing fix; reproduced in a unit test
- **Symptom**: an HTTP/2 request's `content-length` reached the handler as sent: `5, 5` or `abc` made Foy's
  `getContentLengthLong()` throw `NumberFormatException`. A body shorter or longer than the declared length was
  delivered as is, though RFC 9113 §8.1.1 makes such a request malformed: behind a proxy that translates HTTP/2 to
  HTTP/1.1 with the declared length, the two sides frame the body differently (the request smuggling class).
- **Minimal repro**: `Http2ContentLengthUnitTest` (14 cases: a shorter body, a longer one, a length without DATA,
  trailers ending a shorter body, nine values that are not one decimal number, two different values: all served or
  delivered, no reset); red before the fix.
- **Cause**: the HTTP/2 request path never looked at `content-length`.
- **Fix**: once the request head is complete, its `content-length` fields must each be 1 to 18 digits and all the
  same, and a request whose `HEADERS` carries `END_STREAM` must declare 0; the length is recorded on the stream. Each
  DATA frame is counted before its bytes reach the body: one past the length, or an end of the request (a last DATA
  frame or trailers) short of it, resets the stream with `RST_STREAM(PROTOCOL_ERROR)`, counted against the peer's
  reset budget. A request without `content-length` is not checked. Foy's `getContentLengthLong()` still throws on an
  unparseable value; over HTTP/2 it no longer gets one. No public API change.

## BUG-20261210-33 — HTTP/2: a failure of the frame loop logged request bytes unescaped, with a stack trace at WARNING

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-requests`
- **Module**: `chappe-http` (`Http2Connection.run()`)
- **Origin**: review of the HTTP/2 hardening batch, after an unknown `:method` (fixed by BUG-20261205-104) and an
  empty field name (BUG-20261209-115) reached this path; read, and unit-tested on the line it now writes
- **Symptom**: any `RuntimeException` on the frame loop was logged at `WARNING` with its stack trace. Its message may
  hold bytes the client chose (an `IllegalArgumentException` naming a decoded field did), CR and LF included: a
  client that finds such a path forges log lines and floods the log with stack traces, one per connection.
- **Minimal repro**: none end to end: no known input reaches the path any more (BUG-20261210-31 closed the last one
  found, a `BufferUnderflowException`). `Http2ConnectionDefectTest.theFailureLineEscapesTheMessage` asserts the line.
- **Cause**: the throwable was handed to the logger as is.
- **Fix**: one line at `WARNING`, the exception class and its message with every character outside printable ASCII
  escaped (`\r`, `\n`, `\t`, `\xHH`, `\uHHHH`, a backslash doubled), cut after 256 characters; the stack trace at
  `DEBUG`. The connection still ends with `GOAWAY(INTERNAL_ERROR)`. No public API change.

## BUG-20261210-32 — HTTP/2: a malformed request ended the whole connection

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-requests`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: review of the HTTP/2 hardening batch (BUG-20261209-115 to 118); reproduced in a unit test
- **Symptom**: an HTTP/2 request carrying a connection-specific field, a `te` other than `trailers` (`te: Trailers`
  included: the comparison was case-sensitive), a pseudo-header that was unknown, repeated, after a regular field or
  missing, or an empty `:path`, and a request whose trailers carried a pseudo-header, ended the connection with
  `GOAWAY(PROTOCOL_ERROR)`, and with it every other stream multiplexed on it. RFC 9113 §8.1.1 makes each of these a
  malformed request, a stream error `PROTOCOL_ERROR`.
- **Minimal repro**: `Http2MalformedRequestUnitTest` (12 malformed heads followed by a valid request on stream 3:
  `GOAWAY`, stream 3 never answered; `te: Trailers`: `GOAWAY`; a pseudo-header trailer: `GOAWAY`); red before the fix.
- **Cause**: `checkField`, `pseudoHeaderBit`, `checkRegularField`, `extractPseudoHeaders` and `TrailerSink` threw
  `Http2ConnectionException`, which ends the frame loop.
- **Fix**: they throw a private `MalformedRequestException` (no stack trace, no request value in its message), on
  which `completeHeaders` resets the stream with `RST_STREAM(PROTOCOL_ERROR)` before any handler runs, counted against
  the peer's reset budget as any stream error the server answers (MadeYouReset); the DATA already on its way is
  ignored. A pseudo-header in trailers makes the trailers malformed, as a connection-specific field already did.
  `te` is compared without regard to case. No public API change.

## BUG-20261210-31 — HTTP/2: a short padded or prioritized frame was read past its end

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-h2-requests`
- **Module**: `chappe-http` (`Http2FrameReader`)
- **Origin**: code review; reproduced in a unit test
- **Symptom**: a DATA or HEADERS frame with the PADDED flag and no payload, or a HEADERS frame with the PRIORITY flag
  and fewer than 5 bytes (6 with PADDED), was parsed anyway: the pad length and priority fields were read from the
  frame that followed, which mostly ended as `GOAWAY(PROTOCOL_ERROR)`, or past the bytes received, which threw a
  `BufferUnderflowException` on the frame loop: a `WARNING` with its stack trace and `GOAWAY(INTERNAL_ERROR)`, as
  often as a client chose to send one. RFC 9113 §4.2 makes such a frame a connection error `FRAME_SIZE_ERROR`.
- **Minimal repro**: `Http2FrameReaderShortFrameTest` (five short frames followed by a PING: `PROTOCOL_ERROR`; a
  padded DATA of no byte at the end of the input: `BufferUnderflowException`); red before the fix.
- **Cause**: `readDataFrame` and `readHeadersFrame` read the fields their flags announce without checking that the
  frame length holds them; only the length left once they were read was checked.
- **Fix**: both readers first check the frame length against the size of those fields (1 byte for PADDED, 5 more for
  PRIORITY on HEADERS) and throw `FRAME_SIZE_ERROR`. A pad length of the whole payload or more stays a
  `PROTOCOL_ERROR` (§6.1). No public API change.

## BUG-20261210-1 — WebSocket: a silent upgraded connection was held for ever

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-websocket-static-grpc` (the connection cap of the accept loop stays open)
- **Module**: `chappe-api` (`WebSocket`), `chappe-http` (`WebSocketConnection`)
- **Origin**: security review; read, then shown by unit tests of the new bound
- **Symptom**: since BUG-20261203-20 a frame once begun, and a fragmented message, are bounded by `readTimeout`,
  but the wait for the next message read the raw channel with no deadline. Chappe's WebSocket sent no ping and had
  no idle timeout, and the accept loop has no connection cap: a client that completed a handshake and stayed silent
  held a descriptor, a virtual thread and two pooled 16 KiB buffers for ever. Foy's `Session.setMaxIdleTimeout`
  defaults to 0.
- **Minimal repro**: `WebSocketIdleTimeoutTest.aSilentPeerIsPingedThenClosedWithGoingAway`: a session whose peer
  sends nothing; before the fix nothing ever came from the server, and the session never ended.
- **Cause**: no bound on the wait between two messages (the `readChannel` of `WebSocketChannels` is the raw one).
- **Fix**: `WebSocket` gains `DEFAULT_IDLE_TIMEOUT` (60 s, the default `idleTimeout` of the server), `idleTimeout()`
  and `idleTimeout(Duration)`, the methods with defaults (binary compatible; the setter of another implementation
  throws `UnsupportedOperationException`, as `maxMessageSize(int)` does). `WebSocketConnection` records the time of
  each byte read from the peer, and a virtual thread per session, started once `onOpen` returned, sends a Ping
  after half the timeout without a byte, then, after the whole timeout, a Close frame with `1001`
  (`idle timeout`) through `sendClose`, so the close handshake is bounded by `readTimeout` as for any close of this
  side; if the session has not ended one more timeout later, it aborts the connection. A live peer answers the
  Ping (RFC 6455 §5.5.2), which starts the timeout again, so a session that is only quiet is kept (since the
  follow-up below, that Pong does not reach `onPong`). `Duration.ZERO` or a negative value disables the bound. `HttpConnection` is not changed:
  the bound lives in the session and does not use the connection's watchdog, which the close hook arms
  (CHAPPE-056).
- **Follow-up on review** (each reproduced red first in `WebSocketIdleTimeoutTest`):
  - a handler runs on the thread that reads the peer, so the time it ran counted as idle: a handler that streamed an
    answer for longer than the timeout had its healthy session pinged, then closed with `1001`
    (`aHandlerBusyForLongerThanTheTimeoutKeepsTheSession`). The time a handler runs is now activity, and so is its
    end; a frame the application sends (`sendText`, `sendBinary`, `sendPing`, `sendPong`) is activity too
    (`whatTheApplicationSendsKeepsTheSession`). The keep-alive Ping and the Close are not.
  - the Pong that answered the keep-alive Ping reached the application's `onPong`
    (`thePongOfTheIdlePingDoesNotReachTheHandler`). The Ping now carries `chappe-idle-ping`, and a Pong with that
    payload is not dispatched.
  - `aPeerThatAnswersThePingKeepsTheSession` gave the peer 200 ms to answer; it now runs with a 4 s timeout.
  - the Javadoc of `idleTimeout(Duration)` said a new timeout applies "at most half the former timeout later"; the
    setter wakes the idle keeper, so it applies at once.
  - on `fix/chappe-misc-limits`: `WebSocketIdleTimeoutTest.aTimeoutSetOnceTheSessionRunsApplies` timed out once
    under load. The keeper thread was started before it was published: a timeout set in between, by a thread that
    `onOpen` released, found no keeper to wake, and a keeper already parked on a zero timeout never saw it. The keeper
    is now published, then started.
- **Open**: Foy does not map `Session.setMaxIdleTimeout` onto `idleTimeout(Duration)` yet (its sessions get the
  default); `ChappeServer` still has no global connection cap.

## BUG-20261210-5 — gRPC client: the setup of a connection held the client's lock, bounded per read only

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-websocket-static-grpc`
- **Module**: `chappe-grpc-client` (`GrpcClient`, `ClientConnection`, new `SetupWatchdog`)
- **Origin**: security review; reproduced
- **Symptom**: `GrpcClient.connection` opened a new connection while holding the client's lock, and
  `ClientConnection.open` bounded the TLS handshake and the wait for the server's SETTINGS with `setSoTimeout`, a
  bound per read. A server (the configured one, or a host on the path of an `h2c` target) that sent its preface one
  byte at a time, each within the timeout, held the opening call far past its deadline, and every other call
  (`lock.lock()`, not interruptible) and `close()` waited behind it. The Javadoc of `connectTimeout` said it bounds
  the connect, the handshake and the preface.
- **Minimal repro**: `GrpcClientSetupTest`: a server writes a SETTINGS header announcing 2,400 bytes, then a byte
  every 50 ms. `aServerThatTricklesItsPrefaceIsCutAtTheConnectTimeout` (connect timeout 500 ms) and
  `aCallDoesNotWaitPastItsDeadlineForAnotherCallsConnection` (a second call with a 300 ms deadline, then `close()`)
  both hung past their 30 s test timeout before the fix.
- **Cause**: the setup was bounded read by read, and done under the lock that guards the client's state.
- **Fix**: a `SetupWatchdog` virtual thread closes the socket once the connect timeout (clamped to the call's
  deadline, as before) has passed since the setup started; the setup and the watchdog race on one state, so the
  setup either returns an open connection or fails with a `SocketTimeoutException` ("The connection setup to ...
  took longer than ... ms"), reported as `UNAVAILABLE` (or `DEADLINE_EXCEEDED` past the call's deadline). The
  client's lock now guards its state only; the opening runs under a second lock, which another call takes with
  `tryLock` bounded by its deadline (past it, `DEADLINE_EXCEEDED`; interruptible), and `close()` takes only the
  state lock: a connection that opens after `close()` is closed by its call, which gets the `IllegalStateException`
  of a closed client. No public API change.
- **Still open**: the host name of the target is resolved (`new InetSocketAddress(host, port)`) before the watchdog
  starts: a slow DNS resolution is bounded by the resolver's own timeouts, not by `connectTimeout`, and still runs
  under the opening lock (other calls wait at most to their deadline). Fixed as BUG-20261210-77.

## BUG-20261210-3 — gRPC: the message of a handler's exception was sent to the client

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-websocket-static-grpc`
- **Module**: `chappe-http` (`GrpcCallRunner`), `chappe-api` (`DefaultRouterBuilder`, `GrpcWebBufferedCall`)
- **Origin**: security review; read, then reproduced with unit tests
- **Symptom**: a gRPC or gRPC-Web handler that threw ended its call `INTERNAL` with `grpc-message` set to the
  exception's message, whatever it held: a JDBC URL, a file path, a class name (CWE-209). The gRPC-Web path over
  HTTP/1.1 did not log the failure at all.
- **Minimal repro**: `GrpcCallRunnerFailureTest.theMessageOfAnExceptionOfTheHandlerIsNotSent` (HTTP/2 and gRPC-Web
  over HTTP/2) and `GrpcWebFailureMessageTest.theMessageOfAnExceptionOfTheHandlerIsNotSent` (gRPC-Web over
  HTTP/1.1): a handler throws `IllegalStateException("jdbc:postgresql://... password=s3cret")`, the client got it
  as `grpc-message`.
- **Cause**: both catch blocks completed the call with `String.valueOf(e.getMessage())`.
- **Fix**: the call ends `INTERNAL` with `internal error`, and the failure is logged at `WARNING` with its stack
  trace. A request Chappe could not read keeps its message, written by Chappe (`GrpcFrameException` over HTTP/2, a
  new package-private `GrpcWebBufferedCall.FrameException` over HTTP/1.1), logged at `DEBUG`; a failure past the
  deadline still ends `DEADLINE_EXCEEDED`, logged at `DEBUG`. The status code does not change (grpc-java answers
  `UNKNOWN`); a handler that wants another message completes the call itself. Visible change: `grpc-message` of a
  failed call; `Http2GrpcTransportTest.assertHandlerFailureEndsTheCallInternal` now expects `internal error`. No
  public API change.
- **Follow-up on review**: a client that cancels its call (or resets its stream) makes the handler's next send or
  receive throw (`IOException: stream N reset`), which the fix logged at `WARNING` with its stack, once per
  cancellation. A failure once the call was completed or cancelled is now logged at `DEBUG`
  (`GrpcCallRunner.failureLevel`, `GrpcCallRunnerFailureTest.aFailureOnceTheCallEndedIsADebugMessage`).

## BUG-20261210-4 — `Filter.gzip` compressed the whole response body into memory before sending it

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-websocket-static-grpc`
- **Module**: `chappe-api` (`Filter`, `GzipBody`)
- **Origin**: security review; reproduced with a unit test
- **Symptom**: `Filter.gzip()` (`--gzip` of `chappe serve`, opt-in) read the whole body through a
  `GZIPOutputStream` into a `ByteArrayOutputStream` inside the filter, before the response was returned, with no
  bound: a large compressible file cost its compressed size per request in flight, and a streamed body of a text
  type was held until it ended, an endless one until the heap ran out, and nothing of it reached the client.
- **Minimal repro**: `GzipBodyTest.theFilterDoesNotReadTheBodyBeforeTheServerSendsIt`: the body is read inside the
  filter (`AssertionError` from the guarded stream); red before the fix. `anEndlessBodyIsCompressedAsItIsRead`
  reads 8 MiB of an endless body through the filter (the old code read it whole first, until the heap ran out; not run).
- **Cause**: `Filter.gzipped` compressed eagerly into a byte array.
- **Fix**: the filter wraps the body in a `GzipBody`, whose stream deflates the source a buffer at a time as the
  server reads it (gzip header, raw deflate, CRC-32 and length trailer), so a response holds the deflater's memory
  and two 8 KiB buffers whatever its length. When the source has nothing more to give at once (`available()` is 0)
  the deflater is flushed (`SYNC_FLUSH`), so a slow stream reaches the client as it comes; a flush ends once a call
  leaves room in the output buffer, as `DeflaterOutputStream` does (asked again, zlib writes another empty block).
  `release()` closes the stream, which ends the deflater, and releases the source once; the deflater is used under
  a lock that a read of the source never holds, so a release from another thread while a read waits is safe.
  Visible change: a compressed response has no `Content-Length` (chunked over HTTP/1.1), and an error of the body
  while it is compressed cuts the response instead of becoming a `500`. `text/event-stream` stays uncompressed. No
  public API change.
- **Follow-up on review**: HTTP/1.0 has no chunked encoding, but an HTTP/1.0 request with `Connection: keep-alive`
  got the compressed answer chunked, as `HttpResponseWriter` chunks any body without a length on a kept-alive
  connection whatever the version (`GzipBodyTest.anHttp10RequestThatKeepsItsConnectionIsNotCompressed`, red; the
  old filter buffered and sent a `Content-Length`). The filter now leaves such a request uncompressed, with its
  length (as nginx's `gzip_http_version 1.1` default does); an HTTP/1.0 request without keep-alive is still
  compressed, delimited by the end of the connection (`GzipFilterTest.anHttp10Client…`, over a socket). Fixing it
  in the connection instead (close an HTTP/1.0 connection after a body without a length) means changing
  `HttpConnection`, which another pull request is changing.
- **Still open**:
  - any other body without a length (`Body.of(InputStream)`, `Body.ofOutputStream`) answered to an HTTP/1.0
    request with `Connection: keep-alive` is still sent chunked: the keep-alive decision of `HttpConnection` does
    not look at the version for a body without a length (behaviour that predates this fix).
  - a compressed answer keeps the handler's `ETag` as it is, a strong one included, although its bytes differ from
    the uncompressed answer's (RFC 9110 §8.8.3 asks for a weak or a different tag), and `Vary: Accept-Encoding` is
    added even when the handler set a `Vary` that already names it, so the header may be duplicated.

## BUG-20261210-2 — `StaticFileHandler`: the in-memory cache had no bound and keyed each alias of a path apart

- **Date**: 2026-12-10
- **Status**: FIXED on `fix/chappe-websocket-static-grpc`
- **Module**: `chappe-api` (`StaticFileHandler`)
- **Origin**: security review; reproduced
- **Symptom**: with `cacheInMemory(true)` (`cache-in-memory` in Vidocq, off by default, on in every runtime example)
  each request path that resolved to a file of 64 KiB or less took an entry of its own, holding its own copy of the
  bytes, with no bound on the entries or the bytes and no eviction. The key was the request path, raw but for `..`
  and NUL, while the file system source normalizes it: `/./a.js`, `/././a.js`, `//a.js`, `/.//a.js` all reach one
  file, up to the 8 KiB request target. 1,500 aliases of one 60 KiB file on one connection grew the heap by about
  82 MiB; requests with no credentials grow it without end (CWE-770). A jar or a named module refuses `.` and empty
  segments; a file system source or an exploded class path (dev mode) does not.
- **Minimal repro**: `StaticFileHandlerCacheTest.anAliasOfACachedPathIsServedFromTheSameEntry` and
  `aFileInAFolderIsCachedOnceWhateverItsAlias`: the file changed on disk after `/a.txt` was cached, `/./a.txt` read
  the new content from a new entry; red before the fix.
- **Cause**: the cache was a `ConcurrentHashMap` keyed by the raw relative path, filled without a check.
- **Fix**: the key drops the empty and `.` segments of the path (a trailing slash kept for a folder), so the aliases
  find one entry. The cache holds at most 1024 entries
  (`MAX_CACHE_ENTRIES`) and 16 MiB (`MAX_CACHE_BYTES`): past either, a file is served from its source, with
  `Last-Modified` and no `ETag`, and is not read into memory. Additions take a lock; a lookup takes none. No public
  API change; the bounds are not configurable. Aliases the key does not see (a different case on a case-insensitive
  file system, a symbolic link) still take entries of their own, within the bounds.
- **Follow-up on review**: the key was canonical, but the request was resolved from the path as sent; a jar or a
  named module refuses `./x.txt` where the file system finds it, so with the class path first and a folder second
  (the runtime's order), `/./x.txt` filled the entry of `/x.txt` from the folder, and every later `/x.txt` got the
  file of the source that comes second (`StaticFileHandlerCacheTest.anAliasKeepsThePriorityOfTheSources`, red,
  cached and uncached alike). `handle` now resolves the canonical path (`canonicalPath`, formerly `cacheKey`) in
  every source: an alias finds what its path finds.

## BUG-20261209-118 — HTTP/2: forbidden characters in field names and values reached the handler

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: review of the HTTP/1.1 head fix (BUG-20261205-104); reproduced end to end
- **Symptom**: `Http2Connection.checkRegularField` checked only the connection-specific fields and `te`. A request
  field whose name held an uppercase letter, a space, a colon, a control, a byte above 0x7E or a delimiter, or whose
  value held NUL, CR, LF or another control, or started or ended with SP or HTAB, reached the handler, and so did such
  a trailer. RFC 9113 §8.2.1 makes these requests malformed; HTTP/1.1 refuses the same bytes. A handler that copied
  such a value into a response field, a log line or a back-end request carried a CR LF it never expected from Chappe.
- **Minimal repro**: `Http2RequestFieldsTest.aFieldNameThatIsNotALowercaseTokenIsRefused` (8 names) and
  `aFieldValueWithAForbiddenCharacterIsRefused` (9 values): all `200`; `Http2TrailerFieldsTest.aMalformedTrailerResetsTheStream`
  (8 trailers, an empty name among them): all delivered; red before the fix.
- **Cause**: no check of the bytes of a field on the HTTP/2 side.
- **Fix**: `isWellFormedField` takes a name that is a pseudo-header's or a token of no uppercase letter, and a value
  of field-vchar, obs-text, SP and HTAB (`HeaderFields.isFieldValue`) with no SP or HTAB at either end. A request
  header section that breaks it is answered `400` on its stream, before the handler runs, the connection going on; a
  trailer section that breaks it resets the stream with `PROTOCOL_ERROR`. Pseudo-header values are checked too
  (`aPseudoHeaderValueWithACarriageReturnIsRefused`, which `:authority`'s own check already refused). The rule is
  stricter than §8.2.1 alone, which only names NUL, CR and LF in a value: it matches what HTTP/1.1 refuses. No public
  API change.

## BUG-20261209-117 — HTTP/2: request trailers delivered framing and connection-specific fields

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: follow-up of BUG-20261205-85, which filters HTTP/1.1 trailers; reproduced end to end
- **Symptom**: `Request.trailers()` of an HTTP/2 request held every field the client sent after the body:
  `content-length`, `host`, `te`, `trailer`, and the connection-specific fields RFC 9113 §8.2.2 forbids in any field
  section (`connection`, `keep-alive`, `proxy-connection`, `transfer-encoding`, `upgrade`). A handler or a filter
  that read one of them from the trailers as a framing or routing field trusted what the client added once the
  message was framed; HTTP/1.1 drops them since BUG-20261205-85.
- **Minimal repro**: `Http2TrailerFieldsTest.framingAndRoutingFieldsAreNotDeliveredAsTrailers` (all five fields
  delivered) and `aConnectionSpecificTrailerResetsTheStream` (served, no reset); red before the fix.
- **Cause**: the trailer sink rejected only pseudo-headers.
- **Fix**: a `TrailerSink` drops `content-length`, `host`, `te` and `trailer`, and resets the stream with
  `RST_STREAM(PROTOCOL_ERROR)` on a connection-specific field (a malformed message is a stream error, §8.1.1); the
  union of both lists is the HTTP/1.1 list. A pseudo-header in trailers stays a connection error. The HTTP/1.1 list
  (`ChunkedInputStream.HEADER_SECTION_ONLY`) is not shared: it is package-private to the HTTP/1.1 codec, and the
  HTTP/2 side treats five of its fields differently. No public API change.

## BUG-20261209-116 — HTTP/2: a `host` field that differed from `:authority` was served

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: review of BUG-20261205-86; reproduced end to end
- **Symptom**: an HTTP/2 request with `:authority: example.com` and `host: other.example` reached the handler, which
  read `Host: other.example` (and `req.uri()` was built from it). RFC 9113 §8.3.1 says a server should treat such a
  request as malformed. A front proxy that routes on `:authority` and an application that trusts `Host` saw two
  different authorities.
- **Minimal repro**: `Http2RequestFieldsTest.aHostThatDiffersFromTheAuthorityIsRefused` (five pairs, among them
  another host, another port, and the default port of the other scheme: all `200`); red before the fix.
- **Cause**: `applyPseudoHeaders` checked that each was `host[:port]`, never that they agreed.
- **Fix**: when a request carries both, they must name the same authority, the host compared without regard to case
  and the default port of `:scheme`, or an empty port, counted as none (`example.com:443` agrees with `example.com`
  over `https`, not over `http`); otherwise `400` on the stream, before the handler runs
  (`aHostThatNamesTheAuthorityIsServed` for the pairs that agree). No public API change.

## BUG-20261209-115 — HTTP/2: a field of an empty name failed the connection with a WARNING and INTERNAL_ERROR

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: review of a reported unknown `:method` that failed the connection with a `WARNING`, a stack trace and
  `GOAWAY(INTERNAL_ERROR)`. That report no longer reproduces: since BUG-20261205-104 a method Chappe does not
  implement gets `501` and one that is not a token `400`, on its stream alone
  (`HostAuthorityValidationTest.anHttp2MethodInAnotherCaseOrUnknownIsNotImplementedOnItsStreamAlone`). The same
  class of failure remained for a field of an empty name; reproduced end to end.
- **Symptom**: HPACK carries a literal field of an empty name. `Http2Connection.checkField` read `name.charAt(0)`,
  which threw `StringIndexOutOfBoundsException` on the frame loop: `run()` logged it at `WARNING` with its stack
  trace and sent `GOAWAY(INTERNAL_ERROR)`, so one request ended every stream of the connection.
- **Minimal repro**: `Http2RequestFieldsTest.aFieldOfAnEmptyNameIsRefusedOnItsStreamAlone` (`GOAWAY` error 2 before
  the end of stream 1); red before the fix.
- **Cause**: the pseudo-header walk assumed a name of one character at least.
- **Fix**: a field of an empty name makes the request malformed (RFC 9113 §8.2.1): `400` on its stream, before the
  handler runs; the connection and its other streams go on. No public API change.

## BUG-20261209-114 — HTTP/2: a client's GOAWAY cancelled its streams in flight

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: seen while reviewing earlier HTTP/2 fixes; reproduced end to end
- **Symptom**: `Http2Connection.handleGoaway` ended the frame loop on any GOAWAY of the client, and the end of the
  connection cancelled every stream. RFC 9113 §6.8 makes GOAWAY a graceful shutdown: the client opens no new stream
  and waits for the ones it opened. A client that shuts down that way (grpc-java and Netty send GOAWAY, then wait)
  lost its pending responses.
- **Minimal repro**: `Http2ClientGoawayTest.aStreamInFlightIsServedAfterTheClientsGoaway` (a handler held, then
  GOAWAY(NO_ERROR) and a PING: the server closed the connection instead of acknowledging the PING and answering the
  stream); red before the fix.
- **Cause**: GOAWAY was handled as the end of the connection.
- **Fix**: a GOAWAY(NO_ERROR) changes nothing: the frame loop goes on, the streams in flight are served, and the
  connection ends when the client closes it, or `idleTimeout` after its last stream. A GOAWAY with an error code
  still ends the connection at once (`aGoawayWithAnErrorEndsTheConnectionAtOnce`): the client closes it after. The
  last stream id of the client's GOAWAY names streams the server opened, and Chappe opens none. No public API change.
- **Fix, second part (review)**: once a GOAWAY(NO_ERROR) no longer ended the connection, two gaps showed that the
  former behaviour had masked. A GOAWAY on a stream other than 0 was taken as a graceful shutdown; it is now a
  connection error `PROTOCOL_ERROR` (RFC 9113 §6.8; `Http2ClientGoawayTest.aGoawayOnAStreamIsAConnectionError`, where
  the PING after it was acknowledged). Repeated GOAWAY frames were free, each with debug data up to the frame size
  (20,000 left the connection alive); every GOAWAY after the first now counts against the budget of frames that serve
  no request (`Http2ControlFrameFloodTest.aFloodOfGoawaysEndsTheConnection`). Both red before this part.
- **Open**: a client that half-closes its side (FIN) after its GOAWAY still has its streams cancelled, as any end of
  the read side does.

## BUG-20261209-113 — HTTP/2: `Server.stop()` neither interrupted nor waited for the handlers of streams

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h2-hardening`
- **Module**: `chappe-http` (`Http2Connection`), `chappe-core` (`ChappeServer`)
- **Origin**: code reading while fixing earlier HTTP/2 issues; reproduced end to end
- **Symptom**: `Http2Connection.completeHeaders` started each stream's handler with `Thread.ofVirtual().start`,
  outside the server's executor. `Server.stop()` shuts that executor down (`shutdownNow`, then `awaitTermination`
  for `shutdownGracePeriod`), which reached the connections' threads, never the streams': `stop()` returned with
  HTTP/2 handlers still running, never interrupted, while an HTTP/1.1 handler is interrupted and waited for.
- **Minimal repro**: `Http2ServerStopTest.stopInterruptsTheHandlerOfAnHttp2StreamAndWaitsForIt` (a handler blocked on a
  latch; after `stop()` it had not been interrupted); red before the fix.
- **Cause**: the stream threads were not tasks of the server's executor.
- **Fix**: `Http2Connection` gains a constructor taking the `Executor` that runs each stream's handler, callable only
  from `chappe-core` (its `OrphanedHandlers` parameter is exported to that module alone); `ChappeServer` passes its
  executor, read at each stream, so `stop()` interrupts the handlers and waits for them as for HTTP/1.1. A task the
  executor rejects (the server stopping) gets `RST_STREAM(REFUSED_STREAM)` instead of failing the connection
  (`Http2StreamExecutorTest`). The other constructors keep a virtual thread per stream. The thread keeps its name,
  `chappe-h2-stream-<id>`. No public API change.

## BUG-20261209-122 — HTTP/1.x: `Connection: close` followed by another token kept the connection

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h1-target-framing`
- **Module**: `chappe-http` (`HttpConnection`); Foy's `ExchangeHold` (its copy of the rule)
- **Origin**: Foy's fix of the exchange release (BUG-20261205-87 in Foy's `BUG.md`), whose test recorded the
  behaviour; reproduced
- **Symptom**: `HttpConnection.isKeepAlive` compared the first `Connection` line as a whole: `Connection: close, TE`,
  `TE, close`, or `TE` then `close` on two lines kept the connection and served the request pipelined after it; over
  HTTP/1.0, `Connection: keep-alive, TE` closed it. A front proxy that reads the field as the token list it is (RFC
  9110 §7.6.1) expects the connection to end and may take what follows for another client's request or response.
  Foy's `ExchangeHold.connectionReused` copies the rule and had the same reading.
- **Minimal repro**: `Http11KeepAliveTest.connectionIsReadAsATokenList` (`chappe-conformance`, 7 of 12 cases red);
  Foy's `ExchangeHoldConnectionReuseTest` with the expected reuse written out (5 of 15 cases red).
- **Cause**: an `equalsIgnoreCase` on `firstOrNull("Connection")`.
- **Fix**: every `Connection` line is split at commas, each element trimmed of OWS and compared ignoring case:
  `close` anywhere ends the connection; over HTTP/1.0, `keep-alive` anywhere keeps it unless `close` is there too.
  The check walks the header arrays without allocating. Foy's copy follows the same rule. No API change.

## BUG-20261209-121 — HTTP/1.1: a bare LF ended a line of the request head, and a `Content-Length` list was accepted

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h1-target-framing`
- **Module**: `chappe-http` (`HttpRequestParser`, `HttpConnection`)
- **Origin**: left open on purpose by BUG-20261205-104, pending a decision; reproduced
- **Symptom**: a LF without the CR before it ended a line of the head, as RFC 9112 §2.2 allows: a front proxy that keeps
  it inside the value, or replaces it with SP, reads `X-A: 1 LF Content-Length: 5` as one field, Chappe as two, and
  the two frame the request differently. `Content-Length: 5, 5` and two lines of `Content-Length: 5` were read as `5`
  (RFC 9112 §6.3 allows it), where a proxy that reads them as invalid and forwards the request with its own framing
  disagrees; the application read the list itself, and Foy's `getContentLengthLong()` threw
  `NumberFormatException` on `5, 5` (read, not run).
- **Minimal repro**: `HttpRequestParserTest.refusesABareLf` (7 cases, red);
  `Http11SmugglingTest.aBareLfInTheHeadIsRefused` (3 cases) and
  `aContentLengthListingOneValueSeveralTimesIsRefused` (4 cases): each answered `200`, or the bytes after the head
  answered as a second request, before the fix.
- **Cause**: the parser's states took any LF for the end of a line; `parseContentLength` folded identical values.
- **Fix**: the parser refuses a LF not preceded by CR anywhere in the head, an empty line before the request line
  included (`400`, `Bare LF in request head`). A request with more than one `Content-Length` line, or a value that
  holds a comma, is answered `400` before any body is read, as Netty and Jetty do by default; the application never
  sees a list. The guards that kept both (`ignoresEmptyLinesBeforeTheRequestLineAndAcceptsBareLf`,
  `identicalContentLengthListIsAccepted`, `duplicateIdenticalContentLengthHeadersAreAccepted`) now assert the refusal.
  **Visible change**: a client that ends its lines with LF alone gets `400`. No API change. HTTP/2 is not changed here.

## BUG-20261209-120 — HTTP/1.1: a request body cut short was answered `500` and logged at `WARNING` with its stack trace

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h1-target-framing`
- **Module**: `chappe-http` (`HttpConnection`, `RequestBodyInputStream`)
- **Origin**: left open by BUG-20261205-85 (third part); reproduced
- **Symptom**: a fixed-length or chunked body that ended early (the client half-closed or closed: an `EOFException`)
  failed the handler's read; when that failure escaped the handler, Chappe answered `500` and logged a `WARNING`
  with the stack trace, once per request. A client that opens connections, sends part of a body and drops them
  fills the logs; a reset or a read deadline went the same way.
- **Minimal repro**: `BodyCutShortTest.aBodyCutShortIsA400LoggedAtDebug` (`chappe-tests`): `POST` with
  `Content-Length: 10` and 5 bytes, as is or wrapped in an `UncheckedIOException`, and a chunked body cut inside a
  chunk or before the last chunk, then a half-close: `500` before the fix, 4 cases red.
- **Cause**: `HttpConnection.dispatch` took only a `MalformedBodyException` for the client's failure; an
  `EOFException` is not one.
- **Fix**: `RequestBodyInputStream` keeps the first `IOException` a read of the body threw. When that very exception
  (by identity, not by class) escapes the handler, as is or among the causes of another exception, the request is
  answered `400` and logged at `DEBUG`; the response carries `Connection: close`, as after any failed body read. This
  covers a body cut short, a reset and a read deadline. A handler that caught the failure and then throws an exception
  of its own that does not carry it keeps its `500` and its `WARNING`
  (`BodyCutShortTest.anUnrelatedFailureAfterACutBodyIsStillA500`); an `EOFException` of the application (another
  stream) is not taken for the body's. No API change. HTTP/2 is not changed here.
- **Still open (review)**: only the first exception of the body is recorded. A handler that catches the failed read,
  reads the body again and lets that second failure escape gets `500` and a `WARNING`: a fixed-length body throws a
  new `EOFException` at each read past its cut (the chunked decoder rethrows the same exception, which is matched).
  Not fixed here (read, not run).

## BUG-20261209-119 — HTTP/1.1: an absolute-form request target kept its whole URI as `path()`, and `Host` could name another host

- **Date**: 2026-12-09
- **Status**: FIXED on `fix/chappe-h1-target-framing`
- **Module**: `chappe-http` (`HttpRequestImpl`, `HttpConnection`, `internal.RequestTargets`), `chappe-api` (`Request.path()`
  Javadoc)
- **Origin**: left open by BUG-20261205-86 (read, not run); reproduced
- **Symptom**: for `GET http://x/public?/admin HTTP/1.1`, `path()` was `http://x/public` while the path of `uri()` was
  `/public`: only a catch-all route matched such a path, and a filter reading `uri()` saw `/public` where the router
  had not routed `/public`. The `Host` field kept the client's value (`Host: other.example`), from which Foy builds
  `getServerName()`, `getServerPort()`, `getRequestURL()` and redirects, while RFC 9112 §3.2.2 tells an origin server
  to ignore it and take the host of the target. Through Foy, a servlet mapped on `/admin/*` did not run for
  `GET http://h.example:8080/admin/secret` (Foy answered `400`).
- **Minimal repro**: `HttpRequestImplLazyUriTest.anAbsoluteFormTargetGivesThePathOfItsUri` (5 cases, red);
  `AbsoluteFormTargetTest` (`chappe-tests`: 4 of 5 cases `404` before the fix); Foy's
  `HostHeaderEndToEndTest.anAbsoluteFormTargetNamesThePathAndTheServer` (`400`).
- **Cause**: `HttpRequestImpl` split the raw target at `?` whatever its form; nothing replaced `Host`.
- **Fix**: for an `http(s)` absolute-form whose authority is `host[:port]` (the only one the parser accepts),
  `path()` and `query()` are the path and query that follow the authority, `/` when the path is empty;
  `uri()` is built from the same path (`http://h` now has the path `/`, and its scheme is in lower case);
  `OPTIONS http://h` is therefore routed as `/`, not as `*`. A target that only starts like an absolute-form (a
  request filled by other means) keeps its raw path. HTTP/2 refuses an absolute `:path`, as before.
- **Fix, second part (review)**: a first version replaced the received `Host` with the authority of the target, as
  RFC 9112 §3.2.2 allows. A front proxy that routes on `Host` then names another host than the handler sees, so
  Chappe now refuses instead, a deliberate choice stricter than the RFC: once the received `Host` passed its checks, a
  `Host` that does not name the authority of the target is answered `400` (`Host does not match the request target`)
  before any handler runs. The hosts are compared ignoring case, and an absent or empty port is the default port of
  the target's scheme (80, 443): `Host: X:80` matches `http://x/`, `Host: x:443` does not. This is Tomcat's default
  (`allowHostHeaderMismatch=false`: a mismatch is a `400`); Tomcat adds a `Host` only to an HTTP/1.0 request that has
  none, and so does Chappe, with the authority of the target. Foy needs no change: the `Host` it reads names the
  authority of `uri()`. An absolute-form with an empty host (`http://:80/`, `http://:/`), which `HostSyntax` took for
  an empty registered name, is now refused by the parser (`400`). Red before this part:
  `AbsoluteFormTargetTest.aHostThatIsNotTheAuthorityOfTheTargetIsRefused` (9 cases),
  `HttpRequestParserTest.refusesAMalformedRequestWithItsStatus` (3 empty-host cases), Foy's
  `HostHeaderEndToEndTest.anAbsoluteFormTargetWithAnotherHostNeverReachesTheServlet`.
- **Visible change**: a handler that read the absolute URI from `path()` now reads its path; a request whose `Host`
  names another authority than its absolute-form target gets `400`. No API change.

## BUG-20261206-112 — Accept loop: a failing `accept()` spun and logged a WARNING at each call (descriptor exhaustion)

- **Date**: 2026-12-06
- **Status**: FIXED on `fix/chappe-accept-loop`
- **Module**: `chappe-core` (`ChappeServer`, new `AcceptLoop`)
- **Origin**: code reading of the accept loop while reviewing BUG-20261206-111; reproduced with a scripted listener
- **Symptom**: `ChappeServer.acceptOne` caught any `IOException` of `accept()`, `EMFILE` and `ENFILE` included, logged
  it at `WARNING` with its stack trace and called `accept()` again at once. Once a client had used up the process's
  descriptors (idle connections, silent WebSocket sessions), the accept thread spun on a core and wrote one stack trace
  per call until a descriptor was freed. A `ClosedChannelException` that was not an `AsynchronousCloseException` (the
  listener closed between two calls) went through the same path and only ended because `running` was already false.
- **Minimal repro**: `AcceptLoopTest.aFailingAcceptBacksOffUpToABoundAndStartsAgainOnceItSucceeds` (8 failures, a
  success, 2 failures: no pause and 10 `WARNING`s before the fix), `aClosedListenerEndsTheLoop` (three `accept()` calls
  after the listener reported itself closed), `anInterruptDuringAPauseEndsTheLoop`; red on the former logic.
- **Cause**: no back-off and no episode in the error path of the loop.
- **Fix**: the loop moves to `AcceptLoop`. After a failed `accept()` it pauses 50 ms, twice as long after each next
  failure, at most 1 s, and starts from 50 ms again after a success, similar to Tomcat's acceptor (which retries the
  first failure at once and caps at 1.6 s). The first failure of an episode is logged at `WARNING` with its exception,
  again at `WARNING` every 5 minutes while the episode lasts, the other failures at `DEBUG`, and the end of the episode
  at `INFO` with the number of failed calls. A `ClosedChannelException` of any kind ends the loop. `stop()` interrupts
  the accept thread after closing the listener, which ends a pause at once; an interrupt ends the loop and keeps the
  thread's interrupt status. The pause and the clock are injected (`Thread::sleep` and `System::nanoTime` in the
  server), so the tests never sleep. No public API change.
- **Fix, second part (review)**: an unchecked exception of `accept()` or of the dispatch to the executor ended the
  loop: the server stayed `isRunning()` with nothing accepting, and only the thread's stderr showed it. An unchecked
  exception of `accept()` is now a failed call like the others (pause, episode); one of the dispatch closes that
  connection, is logged at `WARNING`, and the loop goes on. An `Error` still ends the loop. An episode that never
  recovers repeated no `WARNING`; it now does every 5 minutes. Red before this part:
  `AcceptLoopTest.anUncheckedFailureOfAcceptIsAFailedAccept`, `aDispatcherThatThrowsDropsTheSocketAndTheLoopGoesOn`,
  `anEpisodeThatLastsRepeatsItsWarningEveryFiveMinutes`.

## BUG-20261206-111 — Accept loop: an accepted socket leaked when its setup failed

- **Date**: 2026-12-06
- **Status**: FIXED on `fix/chappe-accept-loop`
- **Module**: `chappe-core` (`ChappeServer`, new `AcceptLoop`)
- **Origin**: security review of the accept loop; the kernel half seen on macOS, the leak reproduced with a scripted
  socket and end to end over TLS
- **Symptom**: in `ChappeServer.acceptOne`, a failure of `configureBlocking`, `setOption(TCP_NODELAY)` or
  `setSoTimeout` was logged at `WARNING` and the accepted channel was neither closed nor registered: macOS fails
  `setOption` with `EINVAL` (`SocketException: Invalid argument`) on a connection reset before `accept()` returned, so
  a client leaked one descriptor per reset connection. In `handleConnection`, both `bufferPool.acquire()` calls stood
  before the `try` (an `OutOfMemoryError` of `allocateDirect` left the channel open and in `activeConnections`), and
  anything but an `IOException` thrown by the connection's setup (an `SSLContext` that cannot create an engine, a
  connection object that cannot be built) deregistered the channel without closing it: the client waited for good,
  and `stop()` no longer knew the socket.
- **Minimal repro**: `AcceptLoopTest.anAcceptedSocketWhoseSetupFailsIsClosedAndTheLoopGoesOn` (`TCP_NODELAY` failing
  with `EINVAL` or an unchecked exception, `SO_TIMEOUT` failing: the socket stayed open, the unchecked one ended the
  accept loop); `ConnectionSetupFailureTest.aTlsConnectionWhoseEngineCannotBeCreatedIsClosed` (a TLS server on an
  `SSLContext` never initialised: the client's read timed out after 10 s instead of seeing the end of the stream).
- **Cause**: the error paths after `accept()` returned did not own the socket.
- **Fix**: `AcceptLoop` closes an accepted socket whose setup fails (`IOException` or unchecked), logs it at `DEBUG`
  (it is the client's failure) and accepts the next one at once, without the back-off of BUG-20261206-112.
  `ChappeServer.dispatch` registers the socket and closes and deregisters it whenever it is not submitted to the
  executor. `handleConnection` acquires its buffers inside the `try` and closes the channel in `finally` unless the
  connection ran to its end or was closed on an `IOException`; what it throws still reaches the thread's uncaught
  exception handler, as before. Chappe keeps no connection counter, so nothing else had to be given back. No public
  API change. The leak from `setOption` was not reproduced with a real reset socket: the window between the reset and
  `accept()` cannot be held open from a test.

## BUG-20261205-104 — HTTP/1.1: a bare CR or a control byte in the request head was dropped instead of refused (request smuggling)

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/chappe-head-control-bytes`
- **Module**: `chappe-http` (`HttpRequestParser`, `HttpConnection`, `RequestTargets`, `Http2Connection`, new
  `HttpTokens`)
- **Origin**: security review of the HTTP/1.1 request head parser; reproduced with the parser alone and end to end
- **Symptom**: `HttpRequestParser` dropped every CR in the version, in a header value, in the whitespace before it and
  at the start of a line, and never checked that a LF followed it. `Content-Length: 4 CR 2` read as `42`,
  `Transfer-Encoding: chun CR ked` as `chunked`, and a line `CR Content-Length: 42` became a framing field. Control
  bytes other than CR were kept in a value, and `HttpConnection` read `Content-Length` and `Transfer-Encoding` with
  `String.trim()`, which strips NUL, VT, FF and every other byte up to SP: `Content-Length: 0x01 42 0x00` read as `42`.
  A field name could hold any byte but `:`, SP, HTAB, CR and LF (`Content-Length VT: 5` was a field of its own).
  `Transfer-Encoding: identity, chunked` was accepted, `identity` skipped. A front proxy that ends a line at a CR,
  keeps or strips these bytes otherwise, or refuses `identity`, finds another body length than Chappe: the bytes it
  forwards as body are read by Chappe as the next request on the upstream connection.
- **Minimal repro**: on one connection, `POST /echo` with `Content-Length: 4 CR 2` (or one of the other fields
  above), a chunked body, then `GET /nobody`: Chappe answered `200` with a 42-byte body, or a second response
  (`Http11SmugglingTest.aBareCrOrAControlByteInTheHeadIsRefused`, `aCodingBeforeChunkedIsNotImplemented`, ten cases red
  before the fix; `HttpRequestParserTest.refusesABareCr`, `refusesAControlByteInAFieldValue`,
  `refusesAFieldNameThatIsNotAToken`, 23 of their 24 cases red; `: v` was already refused).
- **Cause**: each state of the parser took a CR as "end of line, LF to come" and ignored it, with no state to check
  the next byte; no state checked the bytes of a name or a value; `trim()` is not OWS.
- **Fix**: the parser takes a CR before any state does: the next byte must be LF, or the request is refused with `400`
  (RFC 9112 §2.2), wherever the CR stands. A field name must be a token (RFC 9110 §5.1), and a field value, with the
  whitespace before it, may hold SP, HTAB, visible characters and obs-text (`0x80`-`0xFF`), no other control byte
  (RFC 9110 §5.5): anything else is a `400`. `Content-Length` and `Transfer-Encoding` are trimmed of SP and HTAB only.
  A transfer coding before `chunked`, `identity` included (RFC 9112 dropped it), is answered `501`. The checks reuse
  those of the strict chunked decoder (`ChunkSizeLine.isTchar`, `isVisibleOrObsText`, `isBws`). No public API change.
- **Fix, second part (variants found in review)**: each reproduced first, red before this part
  (`HttpRequestParserTest`: 16 cases; `Http11SmugglingTest`: 9; `HostAuthorityValidationTest`: 10).
  - The method was resolved with `HttpMethod.of`, which ignores the case: `head / HTTP/1.1` was served as `HEAD`, a
    response with a `Content-Length` and no body, while a front proxy that follows RFC 9110 §9.1 (methods are
    case-sensitive) knows no `head` method and waits for that body, then takes the next response for it. The wire
    method is now matched case-sensitively (`HttpTokens.method`): another case is a method Chappe does not implement,
    `501`; a method that is not a token (empty, `GET HTAB /`, `G(T`) is a `400`. Over HTTP/2, `:method` follows the
    same rule on its stream alone; `get` was served as `GET`, and an unknown method such as `BREW` threw out of the
    frame loop and closed the whole connection with `GOAWAY(INTERNAL_ERROR)` and a `WARNING`. `HttpMethod.of` keeps its
    public, case-insensitive behaviour.
  - An empty `Transfer-Encoding` value or list element was skipped, and the codings of several lines were joined:
    `Transfer-Encoding:` then `Transfer-Encoding: chunked`, `,chunked`, `chunked ,`, or `chunked` twice read as
    `chunked`. A request with more than one `Transfer-Encoding` line, or an empty element, is now a `400`.
  - The request target accepted any byte but SP, CR and LF: HTAB, NUL, VT, FF, ESC and DEL passed (`GET /path VT
    HTTP/1.0 HTTP/1.1`). A space or a control byte, DEL included, in an HTTP/1.1 target or an HTTP/2 `:path` is now a
    `400` (`RequestTargets`). Bytes above `0x7F` still pass, as before.
  - `HttpTokens` (in `io.vidocq.chappe.http.internal`, not exported but to `chappe-core`) holds the token checks the
    parser, the chunked decoder and the HTTP/2 connection share.
- **Not changed, still open**: a bare LF still ends a line of the head, as RFC 9112 §2.2 allows a recipient to (the
  chunked framing and the trailer section require CRLF, BUG-20261205-85); a front proxy that does not end a line at a
  bare LF, and replaces it with SP, reads one field where Chappe reads two. A `Content-Length` that lists one value
  several times (`5, 5`, or two lines of `5`) is still accepted as RFC 9112 §6.3 allows; a proxy that refuses it or
  reads the first element alone agrees on the length, but one that reads it as invalid and forwards the request with
  its own framing could not. Both are kept for compatibility, pending a decision (since refused: BUG-20261209-121).

## BUG-20261205-101 — HTTP/1.1: a disconnect probe armed while a response body is released outlived the release

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/foy-early-commit-exchange`
- **Module**: `chappe-http` (`HttpConnection`), `chappe-api` (`Request.onDisconnect` Javadoc)
- **Origin**: Foy's fix of BUG-20261205-87 (Foy's `BUG.md`): Foy's `Body.release()` waits for the servlet that is still running after a
  `HEAD`, `204` or `304` was answered, and arms the probe meanwhile to learn that the client left.
- **Symptom**: `Request.onDisconnect` armed from `Body.release()` (after the handler returned) left the probe
  running after the release: it read the connection while the next request was parsed, and the next request
  could not arm one (`onDisconnect` answered `false`). Once that was fixed, a probe that fired went on to the next
  request of the connection: a client that half-closed behind a pipelined request had that request parsed, into the
  same `Request` object, while the producer the release waited for could still read it.
- **Minimal repro**: `DisconnectProbeTest.aProbeArmedWhileTheResponseBodyIsReleasedStopsWithTheRelease`;
  `DisconnectProbeTest.aProbeThatFiresWhileTheResponseBodyIsReleasedServesThePipelinedRequestAfterTheRelease`
  (`HEAD /first` and a pipelined `GET /second`, then a half-close: `/second` must be served, and only after the
  release returned).
- **Cause**: the probe was disarmed only when the handler returned and when the connection closed.
- **Fix**: `HttpConnection` disarms the probe once the response body is released, before it reads the connection
  again: the requests a half-closed client pipelined are parsed only then, and served. A release that returns with
  the thread interrupted (the server stops), or a probe that outlived its disarm, closes the connection instead. The
  Javadoc of `Request.onDisconnect` says the probe may be armed from `Body.release()`, stops with it, and that the
  connection reads nothing into the request while its handler runs or its body's release waits. A first version
  closed the connection after any probe that fired: a client that pipelined `HEAD` and `GET` and then half-closed
  got the `HEAD` only (fixed on the same branch, before any release).

## BUG-20261205-105 — HTTP/1.1: a request body read after its connection ended read the next connection's buffer

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/foy-early-commit-exchange`
- **Module**: `chappe-http` (`RequestBodyInputStream`, `FixedLengthInputStream`, `ChunkedInputStream`,
  `HttpConnection`), `chappe-core` (`ChappeServer`)
- **Origin**: review of Foy's fix of BUG-20261205-87; reproduced on `main` too.
- **Symptom**: a handler that answers before it reads its request body, and reads it later on another thread, on a
  connection that closes after the response (`Connection: close`, a body past the 1 MiB drain budget): once the
  connection ended, its read buffer went back to the server's `ByteBufferPool`, and the next connection read its
  request and wrote its response through it. The body stream still pointed at that buffer: it read the other
  client's bytes, its response with its `Set-Cookie` included (Foy: a servlet that closed its output, then read its
  body, read another client's response).
- **Minimal repro**: `RequestBodyAfterTheConnectionTest` (fixed length and chunked: `POST /early`,
  `Connection: close`, 1.5 MiB sent, the handler answers then reads once another client fetched `/victim`); Foy's
  `ExchangeEndsWithPipelineEndToEndTest.http1AServletThatReadsItsBodyAfterAnsweringReadsItsOwnClientOnly`.
- **Cause**: the body streams read the connection's pooled read buffer and its channel directly, and nothing ended
  them when the connection let the buffer go: after the drain, the lingering close, the reuse for the next request,
  the hand-back to an upgrade, or the server's stop.
- **Fix**: `RequestBodyInputStream` can be detached, under a lock its reads take: a detached stream reads nothing
  more (`read` throws `IOException`, `available` answers 0). `HttpConnection` detaches the body of the exchange
  before it lingers on close, before it parses the next request, before a WebSocket or upgrade takes the connection
  over, and when it ends. A read in progress on another thread finishes first; if it does not within 2 s (a read
  blocked on a silent client), the connection closes without lingering and its buffers are dropped rather than
  pooled (`HttpConnection.buffersReusable()`, read by `ChappeServer`). Likewise when the disconnect probe outlived
  its disarm. The bytes of a body that was not read are no longer handed to a late reader.

## BUG-20261205-85 — HTTP/1.1: the chunked decoder read framing a strict front proxy reads otherwise (request smuggling)

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/chappe-chunked-strict`
- **Module**: `chappe-http` (`ChunkedInputStream`, new `ChunkSizeLine`, `RequestBodyInputStream`, `HttpConnection`)
- **Origin**: security review of the HTTP/1.1 body framing; reproduced end to end before this fix
- **Symptom**: `ChunkedInputStream` was lenient where RFC 9112 §7.1 is not. After a chunk's data it skipped any run of
  CRs then took any one byte as the line end (`1 CRLF x Z`). In a chunk-size line it skipped every CR (`1 CR 5` read
  as `0x15`) and ended the line at a bare LF, in the size and in an extension alike. A `;` before any digit skipped
  the `Empty chunk size` check, so `;x CRLF` was the last chunk. Trailer lines ended at a bare LF with CRs dropped,
  and a stream that ended inside the trailer section (or inside the extension of the last chunk) counted as a
  complete body, its partial trailers delivered. A front proxy that frames the same body strictly, or lenient in
  another way, could place the end of the body elsewhere, and the bytes it forwarded as body were parsed by Chappe
  as the next request on that upstream connection.
- **Minimal repro**: on one connection, `POST /echo` with `Transfer-Encoding: chunked` and the body `1 CRLF a X 0
  CRLF CRLF`, followed by `GET /nobody HTTP/1.1 CRLF Host: localhost CRLF CRLF`: Chappe answered both requests. The
  same with `1 LF a LF 0 LF LF`, `1 CRLF a CRLF 0 LF LF`, `;x CRLF CRLF` and `1 CRLF a CRLF 0 CRLF X-A: 1 LF LF`
  (`Http11SmugglingTest.aChunkedBodyNotFramedByCrlfEndsTheConnection`, all five red before the fix).
- **Cause**: leniency kept on purpose ("some servers only send LF") in `consumeCrlf`, `readChunkSize`,
  `skipUntilLf` and `consumeTrailers`, which ended a line at the first LF and dropped CRs, and delivered what it had
  at an end of stream.
- **Fix**: every framing line ends with CRLF: a bare LF or a bare CR fails the read (`Chunked body line not ended by
  CRLF`). The chunk data is followed by CRLF exactly (`Chunk data not followed by CRLF`). `ChunkSizeLine` checks a
  size line byte by byte against `1*HEXDIG *( BWS ";" BWS token [ BWS "=" BWS ( token / quoted-string ) ] )`: an
  extension with no size, trailing whitespace, an empty name or value, an unterminated quoted string or a control
  byte fails it. An end of stream anywhere in the framing, the trailer section included, is an `EOFException`, and
  the trailers are delivered only once the section is whole. The drain of an unread body uses the same decoder. A
  failed read closes the connection, as before (CHAPPE-013). The drip of CRs after chunk data that
  `Http1BodyWaitBoundsTest` cut with the framing bound (BUG-20261204-05) now fails at the second CR.
- **Fix, second part (trailer lines)**: a trailer line that was not a field line was skipped (no colon, so `0 CRLF
  GET /x HTTP/1.1 CRLF CRLF` swallowed what looked like a request; a whitespace-only line), or read loosely
  (obs-fold, `X-A : 1` with its name trimmed, a NUL or another control byte in the value). Each line must now be
  `token ":" OWS field-value OWS` with no control byte but HTAB (`Invalid trailer field`). The framing, routing and
  connection fields (`Content-Length`, `Transfer-Encoding`, `Host`, `Connection`, `Keep-Alive`, `Proxy-Connection`,
  `TE`, `Trailer`, `Upgrade`) are read and dropped as trailers, never delivered, so nothing merges them into the
  headers (RFC 9110 §6.5.1).
- **Fix, third part (the answer)**: a malformed body whose failure escaped the handler was answered `500` with
  `Connection: keep-alive` (then closed), and logged at `WARNING` with a stack trace, once per request: a client
  could fill the logs. The failures of a malformed body are now a `MalformedBodyException` (package-private, an
  `IOException`); an exception escaping the handler that is one, or has one among its causes, is answered `400`
  and logged at `DEBUG`. A handler that caught it and then failed for another reason keeps the `500` and its
  `WARNING`: a first version took the failed read alone for the reason, and hid such a bug of the application
  behind a `400` (`Http11SmugglingTest.anUnrelatedFailureAfterABrokenBodyIsStillA500`). Every response after a
  failed body read, the handler's own, a `400`, a `413` or a `500`, now carries `Connection: close`. No public API
  change. A body cut short (an `EOFException`) still gets `500` at `WARNING` (since fixed: BUG-20261209-120).
- **Not changed, seen while fixing**: the request head parser (`HttpRequestParser`) drops a CR anywhere in the
  version and in a header value (`Content-Length: 1 CR 0` reads `10`, `Transfer-Encoding: chun CR ked` reads
  `chunked`) and accepts a bare LF as line end. It is not the chunked framing: left for its own fix (the bare CR is
  refused since BUG-20261205-104).

## BUG-20261205-84 — HTTP/1.1: the trailer section of a chunked body was bounded only by `maxRequestSize`

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/chappe-chunked-strict`
- **Module**: `chappe-http` (`ChunkedInputStream`, `HttpConnection`)
- **Origin**: security review of the HTTP/1.1 body framing; reproduced before this fix
- **Symptom**: the request head is bounded by `maxHeaderSize` bytes (8 KiB by default) and 100 fields, but the
  trailer section of a chunked body was bounded only by `maxRequestSize` (10 MiB by default), one line at a time by
  8 KiB. Every field was kept in the request's `Headers`: under the default cap, some 2.6 million 4-byte lines
  (`X: CRLF`) for one request, and more with a larger cap; the drain of a body the handler left unread parsed them
  too.
- **Minimal repro**: a chunked POST whose trailer section holds 101 fields, or, under `maxHeaderSize(1024)`, a
  trailer section of 1,025 bytes, was answered `200` (`ChunkedTrailersTest.aTrailerSectionPastTheHeadLimitsIsRefused`, `ChunkedInputStreamTest
  .boundsTheTrailerSectionByItsSizeAndItsFieldCount`, `BodyDrainTest.aDrainFailsOnFramingThatIsNotRfc9112`).
- **Cause**: `consumeTrailers` had no bound of its own.
- **Fix**: the section is bounded as the head is: at most `maxHeaderSize` bytes, its CRLFs included (`Trailer section
  exceeds N bytes`), and at most 100 fields, dropped ones included (`Too many trailer fields (max 100)`). Both fail
  the read as a malformed body (BUG-20261205-85): `400` when the failure escapes the handler, and the connection
  closes. The drain uses the same decoder, so it is bounded the same way.

## BUG-20261205-86 — `Request.uri()` trusted a `Host` (or `:authority`) holding `/`, `?` or `#`, and any target

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/chappe-host-uri`
- **Module**: `chappe-http` (`HttpConnection`, `HttpRequestParser`, `Http2Connection`, `HttpRequestImpl`, new
  `internal.HostSyntax` and `internal.RequestTargets`)
- **Symptom**: `HttpRequestImpl.buildUri` concatenated the scheme, the raw `Host` value and the request target, and
  nothing checked the syntax of `Host`, nor of an HTTP/2 `:authority` or `host` field. `Host: x/public?` with the
  target `/admin/secret` gave `uri()` = `http://x/public?/admin/secret`, whose path is `/public`, while `path()` and
  `pathInfo()`, what the router matches, stayed `/admin/secret`. A filter that reads `uri().getRawPath()` (Cassini's
  `UriInfo.getPath()`) saw `/public` while the `/admin` resource ran. Foy built `getServerName()`,
  `getRequestURL()` and redirect `Location`s from the same `Host`. HTTP/1.0 requests had no `Host` check at all, and
  an HTTP/2 `:scheme` was not checked either. The target split `uri()` the same way: nothing checked its form.
  `GET /admin#/public` gave `uri()` path `/admin` and `path()` `/admin#/public`; with no `Host` (HTTP/1.0) or an empty
  one, or an HTTP/2 request without `:authority` or with an empty one, `GET //admin/public` gave `uri()` authority
  `admin` and path `/public`, and `GET javascript:/admin` a `uri()` of scheme `javascript`.
- **Minimal repro**: `HttpRequestImplLazyUriTest.aHostThatIsNotAnAuthorityNeverMovesThePathOfTheUri` (raw path
  `/public`, expected `/admin/secret`), `aPathThatStartsWithTwoSlashesNamesNoAuthority` (authority `admin`),
  `aTargetOfNoFormStaysAPath`; `HostAuthorityValidationTest` (`chappe-tests`): `GET /admin/secret` with
  `Host: x/public?` over HTTP/1.1, HTTP/1.0 and HTTP/2 (`:authority`, `host`) was served with `200`; so were
  `GET /admin#/public`, `GET javascript:/admin`, `GET http://a@evil.example/admin`, `GET *`, `CONNECT /admin`, and the
  HTTP/2 `:path`s `/admin#/public`, `javascript:/admin` and `*` with `GET`; `//admin/public` without a host answered
  `admin|/public|//admin/public` (authority, path of `uri()`, `path()`). All of them run, red before the fix.
- **Cause**: the `Host` check of `HttpConnection.readRequestHead` counted the lines of an HTTP/1.1 request only;
  `Http2Connection.applyPseudoHeaders` copied `:authority` to `host` as it came. The parser took as the target any run of
  bytes without space, CR or LF, even an empty one, and `buildUri` let `java.net.URI` read a relative target, where
  `//admin` is an authority and `javascript:` a scheme.
- **Fix**: `HostSyntax.isHost` checks RFC 9110 §7.2 `uri-host [":" port]`: a registered name (unreserved, sub-delims,
  percent-encodings), an IPv4 address or an IPv6 literal in brackets, and a port of at most five digits up to 65535.
  An `IPvFuture` literal, which `java.net.URI` cannot parse, and an IPv6 zone are refused. HTTP/1.x answers `400` to
  an invalid `Host` in every version, and to more than one `Host` line in HTTP/1.0 too (RFC 9110 §7.2). HTTP/2
  answers `400` on the stream alone, through the path of the `431` of an oversized header list, to an invalid
  `:authority` or `host` field, more than one `host` field, or a `:scheme` that is not an RFC 3986 scheme; the
  connection serves its other streams. `RequestTargets` checks the form of a target (RFC 9112 §3.2): the parser
  answers `400` to a target that is not an origin-form, an `http(s)` absolute-form whose authority is
  `host[:port]` (no userinfo), the `*` of an `OPTIONS` or the `host:port` of a `CONNECT` (the only form a `CONNECT`
  takes), or that holds a `#`. HTTP/2 answers `400` on the stream to a `:path` that is not an origin-form or the `*`
  of an `OPTIONS`, or that holds a `#` (RFC 9113 §8.3.1). `buildUri` takes the authority from the `Host` (only a
  `host[:port]`), an absolute-form or an authority-form target, never from a path: without an authority, a path
  that starts with `//` gets an empty one (`////admin/public`, authority `null`, path `//admin/public`), a target of
  no form is read as a path, and a `#` is escaped, for a request filled by other means. An `OPTIONS *` is now the
  URI of the server (`http://host`), a `CONNECT` the URI of its authority.
- **Guards**: `HostSyntaxTest` (each accepted value parses with `java.net.URI` with the path of the target),
  `HttpRequestParserTest`, `HttpRequestImplLazyUriTest`, `HostAuthorityValidationTest`, Foy's
  `HostHeaderEndToEndTest` (`getRequestURL()` and redirects from an IPv6 literal, and no servlet runs on an invalid
  `Host`).
- **Left open**: an absolute-form target leaves `path()`, and so what the router matches, as the whole URI
  (`http://x/admin`) while `uri()` has the path `/admin`: only a catch-all (a mount on `/`) matches such a `path()`,
  and a path filter sees `/admin` where the router did not route `/admin` (read, not run). A follow-up should take
  the path of an absolute-form target as `path()` (done: BUG-20261209-119). A path that
  `java.net.URI` refuses (`/a|b`, `/%zz`) is still served, and `uri()` throws `IllegalArgumentException` in a
  handler that asks for it (documented by `HttpRequestImplLazyUriTest.pathAndQueryNeverBuildTheUri`). A `host` field
  that differs from `:authority` is not refused (RFC 9113 §8.3.1 says SHOULD); the `host` field wins, as before, and
  is checked.

## BUG-20261205-96 — `TlsCloseBoundTest` closes before its stalled writer has written anything, under load

- **Date**: 2026-12-05
- **Status**: FIXED on `fix/chappe-tls-close-test-stall` (Vidocq/vidocq#972), first under the id BUG-20261205-91, which
  Dirac's BUG.md holds too
- **Module**: `chappe-tests` (`TlsCloseBoundTest`, test code only)
- **Symptom**: in a parallel build of the whole reactor with its tests (`-T 1C`),
  `aPeerThatStopsReadingCannotPinTheClose` failed: `the close_notify write must have blocked until the close budget
  (0 ms)`.
- **Minimal repro**: a 500 ms pause at the start of the test's raw writer: the three cases fail every time (0 or 1 ms).
- **Cause**: the test stalls the server's socket with a 32 MiB raw write, and considered it stalled once the writer had
  not ended after 300 ms. On a loaded machine the writer had not written a byte yet (the 32 MiB buffer alone takes
  time), so the close_notify went out at once. Chappe was not at fault.
- **Fix**: the test waits until the writer has written bytes and written no more for 300 ms, 10 s at most.

## BUG-20261204-08 — HTTP/1.1: a file body sent with `sendfile` ignored `writeTimeout` and spun while the client did not read

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-sendfile-timeout`
- **Module**: `chappe-http` (`HttpResponseWriter`, `ConnectionWatchdog`)
- **Origin**: security review of the cleartext HTTP/1.1 write path; reproduced on macOS and Linux before this fix
- **Symptom**: on a cleartext connection, a `FileBody` (`Body.ofFile`, the filesystem source of `StaticFileHandler`,
  `chappe serve`) was sent by `FileChannel.transferTo` with no deadline. When the client stopped reading, the
  connection was never closed. On a virtual thread, as the server runs every connection, the JDK makes the socket
  non-blocking, so `transferTo` returned 0 and the loop retried with `Thread.yield()` for good, burning a core:
  21 to 23 s of CPU over a 10 s stall, on macOS and on Linux alike. On a platform thread the socket stays blocking
  and `sendfile` blocked with no deadline. A file that shrank below its announced length made `transferTo` return
  0 for good too: the server spun after sending what the file still held, and the client waited for the rest.
- **Minimal repro**: `SendfileWriteBoundTest` (`chappe-tests`): a client with a 4 KiB receive buffer asks for a
  64 MiB file and never reads, `writeTimeout` 500 ms, the connection run on a virtual thread and on a platform
  thread; and a 4 MiB file cut to 1 MiB in the handler once its `FileBody` is built. Red before the fix, on macOS
  and in `eclipse-temurin:25-jdk` (Linux): the connection still ran after 10 s in the four cases.
- **Cause**: `transferFile` never armed the connection's watchdog, and took a 0 from `transferTo` for a busy socket
  to retry at once, where it is `EAGAIN` on a non-blocking socket, or the end of a file that shrank.
- **Fix**: each `transferTo` is bounded by the connection's watchdog with `writeTimeout`
  (`ConnectionWatchdog.transferTo`), and hands the socket at most 256 KiB, so that a blocking `sendfile` is bounded
  about a socket that refuses bytes, not about a large file reaching a slow client. When it returns 0, the next
  bytes, a write buffer at most, are read from the file and written with the bounded write of every other body,
  which parks until the socket takes them or the watchdog closes it; `sendfile` resumes after it. A read that finds
  the end of the file before the announced length throws an `IOException`, and the connection closes on a
  truncated response. A writer with no watchdog does not use `sendfile` and copies the file the same way.
- **Guards**: `SendfileWriteBoundTest` also checks that the threads of the JVM spend less than half the stall in CPU,
  and that a file range at an offset still arrives byte for byte; the chappe suites pass, `LargeStaticFileTest`,
  `WriteTimeoutTest` and the `StaticFileHandler*` tests included, on macOS and on Linux.
- **Left open**: none known. TLS sends a file body through the stream path, already bounded.

---

## BUG-20261204-07 — HTTP/2: a request body reader on another thread waited forever once its response failed

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-h2-connection-window`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: noticed while reviewing the reset paths of BUG-20261203-19; read first, reproduced before this fix
- **Symptom**: a response that failed once begun (a response body that throws mid-send, a field the HPACK encoder
  refuses) reset its stream with `RST_STREAM(INTERNAL_ERROR)` without cancelling it, then dropped it from the
  stream map. A thread reading the request body apart from the handler thread (a gRPC worker, the handler's own
  executor) got no wake-up: with no read timeout, as on a gRPC stream, it waited forever, and the end of the
  connection, which cancels the streams of the map, no longer reached it. An `Error` the dispatch does not catch
  (anything but `LinkageError`, `AssertionError` and `StackOverflowError`, such as `OutOfMemoryError`) left the
  stream with no `RST_STREAM` at all: the client waited for its `END_STREAM` too.
- **Minimal repro**: `Http2FailedResponseReaderTest` (`chappe-http`): a handler starts a reader of the request
  body on a virtual thread, then returns a response whose body throws on its first read, an
  `IllegalStateException` in one case and an `Error` in the other; the request body never ends and has no read
  timeout. Red before the fix in both cases: the reader still waited 5 s after the dispatch returned.
- **Cause**: `resetAbortedStream` called `writeRstStream(stream, INTERNAL_ERROR, false)`: the cancel, which wakes
  the body reader, was left out, and `finishStream` removed the stream from the map. The reset ran in a
  `catch (IOException | RuntimeException)`, so an `Error` skipped it.
- **Fix**: `resetAbortedStream` cancels the stream as it resets it, as every other reset of the server does: its
  body reader fails with an `IOException`, the response body attached to it is released, and a sender waiting for
  a window stops. `dispatchStream` and `rejectHeaderList` reset the stream in their `finally` block whenever the
  response did not complete, whatever ended it; an `Error` still goes up the handler thread afterwards.
- **Guards**: the chappe-http, chappe-core, chappe-tests, chappe-conformance and chappe-grpc-client suites pass,
  `Http2ResetStreamGuardsTest` and `Http2StreamResetOnceTest` included (one `RST_STREAM` per stream).
- **Left open**: none known. A gRPC handler that throws is not this path: `GrpcCallRunner` completes its call with
  `INTERNAL`, and the end of the dispatch then stops an unread request body with `RST_STREAM(NO_ERROR)`, which
  already cancelled the stream.

---

## BUG-20261204-06 — HTTP/2 streams sending at once spent the connection send window past its end

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-h2-connection-window`
- **Module**: `chappe-http` (`Http2Connection`, `Http2Stream`)
- **Origin**: noticed while reviewing the HTTP/2 stall timeouts (BUG-20261203-19), first read only; reproduced on
  `main` with 100 concurrent streams before this fix
- **Symptom**: the server sent `DATA` past the peer's connection flow-control window whenever several streams
  sent at once and the connection window was the binding limit. With 100 streams the server sent 3,616 bytes past
  the 65,535-byte window, and one `WINDOW_UPDATE(0, 1000)` drew up to 5,760 bytes. A client that enforces the
  window (Go `x/net/http2`, nghttp2) ends the connection with `GOAWAY(FLOW_CONTROL_ERROR)`, so legitimate traffic
  fails: a page with many resources, a gRPC server with concurrent calls on one connection.
- **Minimal repro**: `Http2SendWindowReservationTest` (`chappe-http`), on a connection whose wire is a byte
  array. `aStreamDoesNotSpendTheConnectionWindowAnotherStreamIsWriting`: 1,000 bytes of window left, a first stream
  writing them held mid-flush, a second stream sending 1,000 bytes; red before the fix, 1,000 bytes past the
  window. `concurrentStreamsSpendTheConnectionWindowExactly`: 100 streams of 1,000 bytes; red before the fix,
  100,000 bytes written against 65,535.
- **Cause**: `waitForSendWindow` read both windows, `sendDataChunked` and `sendResponse` (`writeFlowControlled`)
  wrote the frame, and only then decremented both windows. Every stream that read the connection window between
  another's read and its decrement saw the same bytes, and the write lock serialised the writes, not the windows.
- **Fix**: `reserveSendWindow` takes the bytes of each `DATA` frame from both windows before the write, each with
  a compare-and-set: first from the stream window, once it holds the send floor of BUG-20261204-03
  (`Http2Stream.reserveSendWindow`), then from the connection window, which has no floor; what the connection
  window could not cover goes back to the stream window. A write that fails (a stream reset, checked under the
  write lock; a transport cut or timed out) gives both reservations back (`writeReserved`) and wakes the senders
  parked on the connection window. Nothing is reserved while a sender waits: one that finds the connection window
  taken since it read it gives its stream reservation back and waits again, so no stream holds bytes another could
  send, and no new lock is taken. The stall timeouts of BUG-20261203-19 and the send floor are unchanged. A
  connection `WINDOW_UPDATE` now checks the 2^31-1 bound and credits in one compare-and-set, and a reservation
  given back saturates at 2^31-1.
- **Guards**: `aWriteRefusedOnAResetStreamGivesTheWindowBack` (a write refused on a stream the peer reset gives its
  1,000 bytes back: another stream then sends the whole window), and
  `whatTheConnectionWindowCouldNotTakeGoesBackToTheStreamWindow` (a stream with 100,000 bytes of window and 1,000
  of connection window sends 1,000 and keeps 99,000). The chappe-http, chappe-core, chappe-tests,
  chappe-conformance and chappe-grpc-client suites pass, `Http2ResetStreamGuardsTest` included. h2spec 2.6.0
  (h2c, `chappe serve`): every case of 6.5.3, 6.9, 6.9.1 and 6.9.2 passes.
- **Review of the fix** (read, not reproduced): once a reservation given back credits the stream window
  concurrently, its overflow checks, a stream `WINDOW_UPDATE` and a change of `SETTINGS_INITIAL_WINDOW_SIZE`, read
  the window then added to it, so a peer pushing it past 2^31-1 could wrap it negative instead of getting
  `FLOW_CONTROL_ERROR`. Both now go through `Http2Stream.creditSendWindow`, checked and applied in one
  compare-and-set, as the connection window's credit is. `Http2StreamSendWindowTest` covers its bounds and a race
  of credits against reservations given back. `Http2Stream.consumeSendWindow`, public, is kept but no longer
  called.
- **Design choice**: the windows stay lock-free (`AtomicInteger`); a lock around read, write and decrement would
  have held the connection window across a write blocked on a slow peer. A `WINDOW_UPDATE` overflow check does not
  count the bytes reserved by a write in progress: a client that keeps its window at 2^31-1 may credit them before
  the write returns, and counting them would end its connection wrongly. The cost is that a peer could take the
  window past 2^31-1 by crediting, during a write that then fails, bytes it never received; the give-back
  saturates instead of failing the connection.
- **Left open**: none known. `chappe-grpc-client` (`ClientConnection`) keeps its own send windows and already
  takes them under one lock before it writes (`acquireSendWindow`); a write that fails there ends the connection,
  so nothing needs giving back (read, not tested).

---

## BUG-20261204-03 — HTTP/2 PING, SETTINGS, empty DATA and DATA on forgotten streams had no rate limit

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-h2-abuse-limits`
- **Module**: `chappe-http` (`Http2Connection`, `Http2FrameWriter`, new `PeerBudget`)
- **Origin**: found while reviewing BUG-20261203-19
- **Symptom**: the CVE-2019-9512 to 9518 class, CPU only. A peer could send without end, each frame costing the
  server work and serving no request: `PING` and `SETTINGS`, each acknowledged with a frame and a flush (a
  `SETTINGS` may also walk every stream); `DATA` frames of no flow-controlled byte, which no window bounds; `DATA`
  on a closed stream the server no longer remembers (it remembers the last 256 it reset), each answered with
  `RST_STREAM(STREAM_CLOSED)`, so a peer cycling over 300 closed streams made every `DATA` frame cost a frame;
  `WINDOW_UPDATE` frames of a few bytes: with `SETTINGS_INITIAL_WINDOW_SIZE` 1 and a `WINDOW_UPDATE(1)` per byte,
  a response of 30,000 bytes went out as 30,000 `DATA` frames, each written and flushed by its handler. The
  writes are synchronous and bounded by `writeTimeout`, so no queue grew: the cost is CPU and syscalls.
- **Minimal repro**: `Http2ControlFrameFloodTest` (`chappe-tests`), each case while the client reads what the server
  sends: 20,000 `PING`, 20,000 `SETTINGS`, 20,000 empty `DATA` on an open stream, 20,000 one-byte `DATA` cycling
  over 300 completed streams (each red before the fix, "20000 frames, and the connection lives on"), and a window
  opened one byte at a time (red, "the whole response came, in 30000 DATA frames").
- **Cause**: only resets of running streams (BUG-20261203-19), empty `CONTINUATION` frames and header blocks were
  bounded; nothing counted the other frames that serve no request.
- **Fix**: a second token bucket per connection, next to the reset one, both now a `PeerBudget`: 1,000 frames,
  refilled at 100 per second, and nothing else; an empty bucket ends the connection with
  `GOAWAY(ENHANCE_YOUR_CALM)`. It counts:
  - a `SETTINGS` that is not an ACK;
  - a `PING` that is not an ACK, unless the server wrote `DATA` since it answered the previous `PING`
    (`Http2FrameWriter` counts the `DATA` frames it writes). A gRPC client measures its bandwidth-delay product with
    a `PING` each time it receives `DATA` with none outstanding, up to one per round trip on a fast link; gRPC's own
    servers let such pings through the same way;
  - a `DATA` frame of no flow-controlled byte that does not end its request, or any on a reset stream (ignored,
    yet bounded by no window), and a `DATA` frame on a closed stream answered with `RST_STREAM`;
  - a stream opened past `SETTINGS_MAX_CONCURRENT_STREAMS` open streams, refused. A stream refused while the
    client is within that limit, for handlers that run on after their stream was reset or their connection ended
    (BUG-20261204-02), is a client retrying: it counts against a third bucket, of 10,000 refilled at 1,000 per second.

  A window opened a few bytes at a time is not counted but floored: a stream sends what is left of a write only
  once its window holds that much, 1 KiB, or half the peer's `SETTINGS_INITIAL_WINDOW_SIZE` (at least one byte),
  whichever is least (`Http2Connection.sendFloor`). The connection window has no floor: a few bytes of it feed one
  stream, which takes them all.
- **Review of the first fix** (all three reproduced): it did not count `WINDOW_UPDATE` (the one-byte window above
  went through, 20,001 `DATA` frames and no `GOAWAY`); each `DATA` frame the server wrote added a token for good,
  so the one-byte window banked a token per byte (15,000 `PING` answered after a 20 KB response); and a client
  retrying streams refused for its peer's orphaned handlers got `GOAWAY(ENHANCE_YOUR_CALM)` after about 1,000 of
  them. Red before the second fix: `aWindowOpenedOneByteAtATimeEndsTheConnection` (replaced in the third fix),
  `dataReceivedEarlierDoesNotPayForAFloodOfPingsLater` (15,000 messages, then 12,000 `PING` all answered), and
  `Http2HandlersOutliveConnectionTest.aClientRetryingStreamsRefusedForItsPeerIsNotCut`.
- **Second review** (findings reproduced): raising `SETTINGS_INITIAL_WINDOW_SIZE` one byte at a time opened every
  stalled stream by a byte for one counted `SETTINGS`, the connection window kept open by large, uncounted
  `WINDOW_UPDATE(0)` (112,111 one-byte `DATA` frames for 1,122 `SETTINGS`); counting `WINDOW_UPDATE` under 1 KiB
  cut slow readers that credit each read (Go once its window is full, h2load `-w 10`); streams refused for orphaned
  handlers were free and unbounded (30,000 answered with `RST_STREAM`); a client that cancelled its 100 calls and
  retried one at a time was cut after about 1,000 refusals, the running handlers counting as its limit. Red before
  the third fix: `aWindowRaisedOneByteAtATimeBySettingsMakesNoOneByteFrames` (7,084 `DATA` frames for 900
  `SETTINGS` on 10 streams; about 11 per stream after), `aWindowOfOneByteOpenedAByteAtATimeIsServed` and
  `aReaderCreditingEachSmallReadIsServed` (`GOAWAY`), and in `Http2HandlersOutliveConnectionTest`
  `aFloodOfStreamsRefusedForItsPeerEndsTheConnection` and
  `aClientRetryingOneCallAtATimeAfterCancellingItsCallsIsNotCut` (cut at retry 1,001).
- **Guards**, green before and after: 3,000 messages on a bidi gRPC stream with a `PING` after each echo (more than
  the budget allows by time alone), a burst of 500 `PING`, a body in 5,000 one-byte `DATA` frames, a reader with a
  4 KiB window it opens 2 KiB at a time for a 256 KiB response, h2spec 6.9.2/2 (a window made negative by
  `SETTINGS_INITIAL_WINDOW_SIZE` 3 then 2, reopened by 2: one byte goes out), and a 1,023-byte window credited at
  half, as nghttp2 does, under writes of 300 then 900 bytes. The last two deadlock (read timeout) with a floor of
  the whole initial window instead of half of it, tried while fixing.
- **Design choice**: non-empty `DATA` is not counted (flow control bounds it), nor any `WINDOW_UPDATE`: the floor
  makes a window opened a byte at a time send nothing until it holds 1 KiB, whatever opened it, a stream
  `WINDOW_UPDATE`, a `WINDOW_UPDATE(0)` or a `SETTINGS` for every stream. Half the initial window, not all of it:
  a client that credits what it read once half its window is consumed (nghttp2, Netty, OkHttp, browsers; Go once
  the credit doubles the server's window) leaves the server more than half of it whenever it waits for `DATA`, so
  no stream waits on a client that waits on it. A peer that lowers its initial window to lower the floor lowers
  every window it holds by as much: from there, a stream sends under 1 KiB only after its own `WINDOW_UPDATE`, or
  after a `SETTINGS` raise that doubles what it sent since (about log2(2 KiB) frames). The wait for a stream window
  restarts whenever the window grows, so a slow reader is not cut by `writeTimeout`. `PRIORITY` and unknown frames
  are not counted: the server skips them at the cost of reading them, as any frame. The budgets are per
  connection, like the other HTTP/2 limits.
- **Left open**: free, one `DATA` frame per stream `WINDOW_UPDATE`, as small as the update when the peer's initial
  window is 1 (h2spec requires it), and one frame of a few bytes per `WINDOW_UPDATE(0)` of a few bytes: one frame
  out per frame in, never more. A `WINDOW_UPDATE(0)` wakes the senders parked on the connection window (at most
  100 per connection), which park again unless they can send. Per counted `SETTINGS`, each stalled stream wakes and
  sends at most one frame, of 1 KiB or more past the first few. A free `PING` needs one new `DATA` frame, whatever
  its size. Connections are not limited, so a peer can spread a flood over many of them, at 100 frames per second
  each once their burst is spent.

---

## BUG-20261204-02 — HTTP/2 handlers outlived their connection, so closing it escaped the handler limit

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-h2-abuse-limits`
- **Module**: `chappe-http` (`Http2Connection`, new `internal.OrphanedHandlers`), `chappe-core` (`ChappeServer`)
- **Origin**: found while reviewing BUG-20261203-19
- **Symptom**: the handler limit of BUG-20261203-19 (`SETTINGS_MAX_CONCURRENT_STREAMS`, 100, running handlers per
  connection) counted per connection only. The end of a connection cancels its streams, but a handler that does
  not read its body nor write (a slow query, a lock, a sleep) runs to its end. A peer that opened 100 streams on
  such a handler, closed the connection and opened another started again from zero: ten connections in a row left
  1,000 handlers running, each holding what the application gave it (a pooled database connection, memory).
- **Minimal repro**: `Http2HandlersOutliveConnectionTest` (`chappe-tests`): five connections in a row, one at a
  time, each opens 100 streams on a blocking handler then closes (FIN, and the test waits for the server's close).
  Before the fix the third connection had none of its 100 streams refused, and the five ran 500 handlers.
- **Cause**: `Http2Connection.runningHandlers` lived and died with its connection; nothing tied the handlers of an
  ended connection to the peer's next one.
- **Fix**: `OrphanedHandlers`, one per server (`ChappeServer`), shared by its HTTP/2 connections. A connection that
  ends charges the handlers it still runs to its peer, an IPv4 address or an IPv6 /64 prefix, and each one releases
  its charge when it returns (one lock orders the charge against a handler that returns at the same time). A new
  stream is refused (`REFUSED_STREAM`) once the connection runs `max - excess` handlers, where `excess` is the
  peer's charge beyond `max` (`SETTINGS_MAX_CONCURRENT_STREAMS`). In the repro the first two connections are served
  in full and every stream of the next three is refused, so the peer holds 200 handlers at most; once they return
  it is served again. Such a refusal does not count against the connection's budget of frames that serve no
  request (BUG-20261204-03): the client is within its limit, and retries. It counts against a generous budget of
  its own, 10,000 refusals refilled at 1,000 per second, as does a refusal for the handlers of the connection's own
  reset streams: a peer that sends streams it knows are refused is cut with `GOAWAY(ENHANCE_YOUR_CALM)`.
  - The system property `io.vidocq.chappe.http2.orphanedHandlersPerPeer` sets how many such handlers a peer may
    leave running for free (a number, default `SETTINGS_MAX_CONCURRENT_STREAMS`), or turns the charge off (`off`).
    It is read when the server is built, at run time, never frozen into an ahead-of-time image, by
    `System.getProperty`, which needs no module access; an invalid value is logged and leaves the default.
  - `OrphanedHandlers` lives in `io.vidocq.chappe.http.internal`, exported to `io.vidocq.chappe.core` alone. What
    stays public: one more `Http2Connection` constructor, taking an `OrphanedHandlers`, which no module but
    chappe-core can name. The other constructors are unchanged and keep a ledger of their own.
- **Review of the first fix**: the charge could not be raised or turned off (clients behind one proxy share it,
  and quiet gRPC streams may hold it long), the ledger was a public class of an exported package, and the test
  depended on a 30 s hold of its handlers; `Http2HandlersOutliveConnectionTest.theChargeCanBeTurnedOff` (red before:
  the third connection was refused) covers the property, and the handlers now block until the test releases them.
  The second review found those refusals free and unbounded (30,000 `HEADERS`, each answered with `RST_STREAM`):
  `aFloodOfStreamsRefusedForItsPeerEndsTheConnection` was red before the refusal budget.
- **Design choice**: options weighed against what each breaks:
  - a server-wide bound on running handlers would refuse the streams of every client, legitimate ones included,
    once enough long gRPC calls run on many connections;
  - interrupting the handlers of an ended connection would stop application code in the middle of its work (a
    transaction, a write), which Chappe never does elsewhere, HTTP/1.1 included; cancelling them is what the end of
    the connection already does, and a handler that neither reads nor writes does not see it;
  - a charge to the peer touches only a peer that left handlers behind, and the first `max` of them are free: a
    client that loses a connection full of running calls (a network blip) and reconnects is served at once. A peer
    that keeps doing it is refused until its handlers return.
- **Left open**: a peer with many addresses (distinct IPv4 addresses, several IPv6 /64) is charged per address. All
  clients behind one proxy or NAT share one charge: they are refused only while more than 100 handlers left by
  their ended connections still run (raise the allowance, or turn it off, with the property above). A peer can still run 100 handlers per connection it keeps open, on as many
  connections as it opens: Chappe has no limit on connections. HTTP/1.1 has the same shape at one handler per
  connection (a handler runs on after its client left), not changed here. Read, not reproduced: the stream handler
  threads are started outside the server's executor, so `Server.stop()` neither interrupts nor waits for them.

---

## BUG-20261204-04 — small gzip gRPC messages still cost 4 MiB each on the heap, with no bound per connection

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-grpc-memory-budget`
- **Module**: `chappe-http` (`GrpcCallImpl`, `GrpcWebCallImpl`, `GrpcCallRunner`, `GrpcFrameReader`, new
  `GrpcInflateBudget` and `GrpcInflation`; one field and its accessor in `Http2Connection`), `chappe-api` (Javadoc of
  `GrpcCall.receive`)
- **Origin**: noticed while fixing and reviewing BUG-20261203-21
- **Symptom**: BUG-20261203-21 bounded each inflated message at 4 MiB, but nothing bounded them together. A gzip
  message of about 4 KiB inflates to the limit, so the handlers of one connection could hold about 1000 times what
  the client sent: 100 streams, 410 KB on the wire, kept 419 MB on the heap while the handlers held their messages.
  It reached every `Router.grpc` route and `Router.grpcWeb` over HTTP/2.
- **Minimal repro**: `Http2GrpcTransportTest.theMessagesHeldAtOnceOnAConnectionShareABudget` (`chappe-tests`): 9
  calls on one connection, each a 4 KiB gzip message of 4 MiB inflated, each handler holding it until all 9 have read.
  Before the fix all 9 got their message (36 MiB held for 37 KB sent); the test wants 8 delivered and 1
  `RESOURCE_EXHAUSTED`, then two more rounds of 8 on the same connection all delivered.
- **Cause**: the decompressor of a call knew only the per-message limit; no state was shared by the calls of a
  connection.
- **Fix**: each `Http2Connection` owns a `GrpcInflateBudget`, 32 MiB by default (8 messages of the maximum size),
  or the number of bytes in the system property `io.vidocq.chappe.grpc.inflateBudget`. The property is read when a
  connection starts, never in a static initializer, so an ahead-of-time image does not freeze it; a bad value keeps
  the default with one warning. A call is charged the inflated size of the last message it received
  (`GrpcInflation`). The charge is given back when the handler asks for the next message, when it completes the call
  on a stream still open (the client then has its status), and in a `finally` once the handler is done, before the
  runner sends its status, however it ended: it returned, threw, saw its stream reset or its deadline pass, or had a
  message refused. A call completed after its stream was cancelled (a reset of the peer, or the deadline watchdog,
  which cancels before it completes) keeps its charge until its handler ends: that handler may still hold the
  message. A message inflated on a thread the handler left behind is charged only while it is inflated. A message
  that does not fit in what is left is refused with `RESOURCE_EXHAUSTED`, as a message past the size limit is, and
  charges nothing; the refusal names the budget, and so does every later read of the call. A message of 64 KiB or
  less once inflated always passes, and is charged too: what a connection is charged never exceeds the budget plus
  64 KiB per call holding a charge (38.25 MiB with the default and 100 streams).
  - Nothing waits for room, so the calls of a connection never wait on one another, and flow control is untouched:
    the compressed bytes are read off the stream before inflation.
  - The messages of one connection are inflated one at a time, each stopping at `min(4 MiB, max(room left,
    64 KiB))`, so the inflation itself never allocates past that bound, whatever the number of streams, and no two
    inflations starve each other with partial reservations. The lock is held only while bytes already in memory are
    inflated (at most 4 MiB of output), never across I/O.
- **Found in review, fixed with it** (both reproduced before the change): eight calls holding their charge made a
  10-byte gzip message of another call fail with `RESOURCE_EXHAUSTED`, hence the 64 KiB floor; a handler that called
  `complete` itself and lingered kept its charge after the client had its status, hence the release in `complete`
  (gRPC and gRPC-Web). A refusal for the budget also no longer says the message exceeds 4194304 bytes at the reads
  after it.
- **Tests**: `GrpcInflateBudgetTest` (`chappe-http`, 21 cases: exhaustion and release between calls, a budget filled
  exactly, small messages whatever is left, the wording of a refusal and of the reads after it, size limit, corrupt
  input, a read after the handler ended, the charge held until the next read, given back when the handler returns,
  throws, completes the call (gRPC and gRPC-Web), is reset while reading or while holding its message, passes its
  deadline, kept while the deadline's status leaves and the handler still holds its message, and the system property).
  Taking out the release at the end of the handler turns red the two cases of a cancelled stream (reset while the
  handler holds its message, deadline): on an open stream the runner's own `complete` gives the share back first.
  Without the release in `complete`, the two cases of a handler completing its call are red.
  `aCallStreamingMoreThanTheBudgetIsServed` (`chappe-tests`) streams 12 messages of 4 MiB inflated on one call: it is
  served, since each read gives back the share of the message before.
- **Design choice**: the budget counts the last message of each call, not everything a call received, so a
  long-lived stream is never refused for its total. Uncompressed messages are not charged: their size is what the
  client sends.
- **Left open**: what the budget does not bound, by design.
  - Only the last message each call received is counted, and only until the handler reads the next one, completes
    the call or returns: a message the application keeps past these points (a handler that collects a stream's
    messages, or lingers after `complete`) is not counted.
  - There is no limit on connections: N connections hold N budgets.
  - Uncompressed messages are not counted: a connection still holds up to 100 uncompressed messages of 4 MiB if the
    client sends them.
  - The budget is set by a system property, not by `ServerConfig`: a component there would be a public API change,
    left for a release that changes `ServerConfig` anyway.
  - Not affected: the HTTP/1.1 gRPC-Web fallback refuses compressed messages; `chappe-grpc-client` inflates nothing.

---

## BUG-20261204-05 — HTTP/1.1: the drain of an unread body, and chunked framing, were bounded per read only

- **Date**: 2026-12-04
- **Status**: FIXED on `fix/chappe-h1-drain-bound`
- **Module**: `chappe-http` (`HttpConnection`, `TimedReadChannel`, `ChunkedInputStream`, `FixedLengthInputStream`,
  `RequestBodyInputStream`, `HttpBodyReader`)
- **Origin**: review of the fix of BUG-20261203-24
- **Symptom**: a client held a connection and its virtual thread far longer than `readTimeout`, sending bytes that
  bring a handler no data, one just under `readTimeout` at a time, over plaintext and TLS.
  - The drain of a body the handler left unread: after the response, up to `maxDrainSize` (1 MiB) wire bytes, with no
    handler involved; at the 30 s default, about a year per connection.
  - While a handler reads a chunked body: one chunk-size line up to 8 KiB (its extensions), any number of CRs after a
    chunk's data, and a trailer section up to `maxRequestSize`, with no data reaching the handler.
- **Minimal repro**: `Http1BodyWaitBoundsTest` (`chappe-tests`), with `readTimeout` at 500 ms and one byte every
  100 ms. Before the fix seven cases were red: an unread `Content-Length` body (plaintext and TLS) and an unread chunked
  body dripped after the response were never closed within the client's 5 s, and a chunk-size line (plaintext and TLS)
  or a trailer section (plaintext and TLS) dripped while the handler reads never cut the handler's read.
- **Cause**: the body streams read through `TimedReadChannel.of`, a bound on each read, for their data, their framing
  and the drain alike; the drain only counted bytes against `maxDrainSize`.
- **Fix**: the drain reads the rest of the body (`RequestBodyInputStream.readRestFrom`) through a new
  `TimedReadChannel.startingWithin` channel, restarted when the drain starts: no read starts once `readTimeout` has
  passed, and each read keeps its bound of `readTimeout`, so the drain ends within twice `readTimeout`. Then the
  connection closes after the response instead of serving a next request. A first version bounded the drain with a
  total deadline (`TimedReadChannel.total`): the review found that a slow upload that keeps progressing, left unread
  (400 KB at 80 KB/s), had the deadline fire in the middle of a read, so the watchdog closed the connection at once
  instead of the lingering close, and the client's next writes failed. With `startingWithin`, the last read of such a
  client returns, the drain stops between two reads, and the connection gets its lingering close: the response, the
  end of stream, and up to 2 s or 1 MiB more read and discarded (`aSlowUnreadUploadEndsWithALingeringClose`, red with
  the total deadline). `ChunkedInputStream` reads each framing element (the line end after a chunk's data, a chunk-size line with its extensions, the trailer
  section) through a `TimedReadChannel.total` channel (BUG-20261203-24) restarted when it starts reading it: the
  element, and the wait before it, must fit within `readTimeout`, or the handler's read throws
  `SocketTimeoutException`. While a drain is under way, the framing left is read from the drain's channel, never from
  the framing channel, whose deadline would start again at each element. Chunk data keeps its bound on each
  read, so a slow upload that progresses is not cut: the guard cases of the test (a chunked upload of twelve chunks,
  one every 100 ms, plaintext and TLS; a `Content-Length` body dripped the same way; lines that arrive in parts within
  the bound) are served.
- **Tests added after review**: the line end after a chunk's data dripped as CRs while the handler reads, a chunked
  body left unread and dripped over TLS, the slow unread upload above, the drain of a chunked body whose framing was
  read through a framing channel (`BodyDrainTest`), and the new channel mode (`TimedReadChannelTotalTest`).
- **Behaviour changes**: a slow client whose body the handler leaves unread loses its keep-alive connection when the
  drain is still under way `readTimeout` after it started. If it keeps sending, it gets the lingering close: the
  response, the server's end of stream (its `close_notify` over TLS), then up to 2 s or 1 MiB during which the server
  still reads and discards; its writes after that fail, as after any lingering close. If it sends nothing for
  `readTimeout` while a drain read waits, the watchdog closes the connection at once, as for any stalled body read;
  the client's writes then fail at once. A client that pauses longer than `readTimeout` in the middle of a chunk-size line or of
  the trailer section is cut; a pause before a line was already bounded by `readTimeout`, now together with the line.
  A zero or negative `readTimeout` disables these bounds with the others. No public API change.
- **Not covered here**: a client that drips data bytes to a handler that reads them, one just under `readTimeout` at
  a time, is still served for up to `maxRequestSize` bytes (each non-terminal chunk carries at least one data byte, so
  framing is bounded per data byte): only a minimum data rate would bound it, and a slow upload that progresses must
  not be cut. HTTP/2 bodies are bounded by their own rules.

---

## BUG-20261205-10 — the index of a sub-folder of class path files was the folder itself

- **Date**: 2026-12-04
- **Status**: FIXED in the pull request that adds this entry (Vidocq/vidocq#949)
- **Module**: `chappe-api` (`StaticFileHandler`)
- **Origin**: a Vidocq application with `vidocq.http.mount.ui.classpath=static`, on 0.5.0
- **Symptom**: `GET /docs/` with `static/docs/index.html`: an empty `200` when the files are in a jar, and no answer
  under `vidocq dev`, where they are on disk: `200` with `Content-Length: 96` and 11 bytes, the names of the files.
- **Minimal repro**: `StaticFileHandlerFolderIndexTest` (`chappe-tests`), a jar and a folder behind a mount. Before
  the fix: `expected: <<h1>docs</h1>> but was: <>`, and `fixed content-length: 96, bytes received: 11`.
- **Cause**: the router strips the trailing slash of a mounted path, so the handler is asked for `docs`. A class loader
  has a resource of that name, the folder: an empty entry of the jar, or on disk a listing read from a URL that
  announces the size of the folder on disk. It was served as a file.
- **Fix**: a resource that is a folder is no file, and its index is looked up, as for a folder of `addPath`. A folder
  without an index is a `404`: on disk, the names of its files were sent.
- **Left open**: any body whose stream ends before its announced length leaves the client waiting on a kept-alive
  HTTP/1.1 connection, until `idleTimeout`: `HttpResponseWriter.writeBody` does not compare the two, as
  `transferFile` does since BUG-20261204-08.

---

## BUG-20261205-15 — a mount on `/`, or on a prefix that ends with `/`, matched nothing below it

- **Date**: 2026-12-04
- **Status**: FIXED in the pull request that adds this entry (Vidocq/vidocq#949)
- **Module**: `chappe-api` (`DefaultRouterBuilder`)
- **Symptom**: with `Router.builder().mount("/", handler)`, `GET /` is answered and `GET /a` is a `404`. The same for
  `mount("/api/", handler)` and `GET /api/items`, or `group("/v1", v1 -> v1.mount("/", handler))`. `mount("", handler)`
  worked.
- **Minimal repro**: `RouterMountTest` (`chappe-tests`). Before the fix: `expected: <200> but was: <404>`.
- **Cause**: a path is below a mount when it starts with the prefix and a slash, `//` for the root.
- **Fix**: the trailing slash of a prefix is dropped when it is mounted. A Vidocq application was not concerned:
  `ChappeMountPoint` already did it.
- **Behaviour changes**: `mount("/", handler)` now takes every path no route matches. Mounts are tried in registration
  order, so one registered after it is not reached: `/` goes last. On `/`, `request.contextPath()` is `""`, no longer
  `/`.

---

## BUG-20261205-11 — the access log dropped the prefix of a mount

- **Date**: 2026-12-04
- **Status**: FIXED in the pull request that adds this entry (Vidocq/vidocq#949)
- **Module**: `chappe-api` (`Filter.accessLog`)
- **Symptom**: a request for `/api/hello` on a router with `filter(Filter.accessLog())` and a mount on `/api` is logged
  as `GET /hello`: two mounts cannot be told apart.
- **Minimal repro**: `RouterMountTest.theAccessLogWritesThePathTheClientAskedForBelowAMount` (`chappe-tests`). Before
  the fix: `expected: </api/hello> but was: </hello>`.
- **Cause**: the filters of a mount are given the request the mounted handler sees, its prefix stripped, and the line
  was written from `request.path()`.
- **Fix**: the line holds the path of the request under its `ForwardingRequest` wrappers, the one the client sent, its
  trailing slash and the prefixes of nested mounts included. What a filter sees of the request does not change.

---

## BUG-20261205-16 — `Filter.gzip()` held server-sent events until the stream ended

- **Date**: 2026-12-04
- **Status**: FIXED in the pull request that adds this entry (Vidocq/vidocq#949)
- **Module**: `chappe-api` (`Filter.gzip`)
- **Symptom**: with `Filter.gzip()`, a client that accepts gzip receives nothing of a `text/event-stream`, its headers
  included, before the stream ends; a stream that never ends is never received, and grows in memory.
- **Minimal repro**: `GzipFilterTest.serverSentEventsAreNotHeldUntilTheStreamEnds` (`chappe-tests`): the second event is
  written once the client has read the first. Before the fix the first bytes came 20 s later, compressed.
- **Cause**: the filter compresses the whole body before it returns the response, and `text/event-stream` is a `text/`
  type.
- **Fix**: a `text/event-stream` is not compressed.
- **Left open**: a streamed body of another compressible type (`text/plain`, `application/json`) is still read to its
  end first. A handler that streams one sends `Cache-Control: no-transform`.

---

## BUG-20261205-17 — `chappe serve` ignored `--fallback`, a root that does not exist and all but one index file

- **Date**: 2026-12-04
- **Status**: FIXED in the pull request that adds this entry (Vidocq/vidocq#949)
- **Module**: `chappe-cli` (`ServeCommand`), `chappe-api` (`StaticFileHandler`)
- **Symptom**:
  - `--fallback /404.html` with `static.spa-fallback` in the YAML: an unknown path still answers `200` with the SPA page.
  - `--root /no/such` starts, and answers `404` to everything.
  - `index-files: [home.html, index.html]`: a folder with an `index.html` and no `home.html` answers `404`.
- **Minimal repro**: `ServeCommandTest` (`chappe-cli`). Before the fix: `expected: <404> but was: <200>`,
  `Expected java.lang.IllegalArgumentException to be thrown, but nothing was thrown`, `expected: <docs index> but
  was: <>`.
- **Cause**: each of the two fallbacks was resolved alone, then the SPA one won; nothing looked at the root; the handler
  takes one index file, and the CLI gave it the first of the list.
- **Fix**: a fallback flag replaces both keys of the YAML; with both flags, the SPA one still wins. A root that is not a
  directory fails the start. `StaticFileHandler.Builder.indexFiles(List)` is new: a folder serves the first index file
  it holds, from disk or the class path, and the CLI gives it the whole list.
- **Behaviour changes**: a root created after the start is no longer served: the start fails.

---

## BUG-20261203-23 — an idle or silent HTTP/2 client held its connection and its thread forever

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-h2-idle-timeout`
- **Module**: `chappe-http` (`Http2Connection`, `Http2FrameReader`, new `Http2Deadlines`)
- **Origin**: found by a security review, the defect BUG-20261203-16 left open
- **Symptom**: `idleTimeout` never applied to an HTTP/2 connection. The preface and the frame loop read with no
  deadline, over h2c (prior knowledge) and TLS (ALPN `h2`) alike, so each of these held a connection, its virtual
  thread and two pooled 16 KiB buffers until the client closed it:
  - a client that connects and sends nothing after the handshake, or part of the preface, or the preface without
    its `SETTINGS`;
  - a client done with its requests that goes silent, or keeps the connection with `PING` or `SETTINGS` frames only;
  - half a frame (part of its 9-byte header, or of its payload), or a `HEADERS` frame without `END_HEADERS` and no
    `CONTINUATION` after it, whatever streams were open;
  - an endless run of empty `CONTINUATION` frames: they add nothing to the header block, so its cap never tripped.
  A first frame other than `SETTINGS` (a `PING`, a `SETTINGS` ACK) was accepted too, against RFC 9113 §3.4.
- **Minimal repro**: `Http2IdleTimeoutTest` (`chappe-tests`), 18 cases over raw sockets, every read bounded by 5 s
  (the eighteenth came with the review, below).
  Before the fix, 14 red, each "the connection is still open 5 s after its last frame" (or still answering
  `PING`/`SETTINGS` after 5 s): idle after the `SETTINGS` exchange, after a served stream, preface cut, preface
  without `SETTINGS`, `PING`s or `SETTINGS` every 150 ms, TLS with no preface, TLS idle after the preface, half a
  frame header, half a frame payload, `HEADERS` without `END_HEADERS`, a first `PING`, a first `SETTINGS` ACK, and
  20,000 empty `CONTINUATION` frames. Three guard cases were green before and after: a stream served for 4 x
  `idleTimeout` is not cut, requests closer than `idleTimeout` keep the connection, a header block in timely
  `CONTINUATION` frames is served.
- **Cause**: `Http2FrameReader.ensureReadable` and `Http2Connection.validateClientPreface` read the transport with no
  deadline. `ConnectionWatchdog` bounds one read at a time, armed by the reading thread, and the idle bound of
  HTTP/2 must be armed by the thread that ends the last stream while the frame loop is already blocked in a read.
- **Fix**: `Http2Deadlines`, one virtual thread per HTTP/2 connection with two deadlines; past either it sends a
  `GOAWAY` (only when `writeTimeout` is positive, so the write is bounded) and closes the transport, which fails the
  blocked read. The `GOAWAY` is `NO_ERROR` for the idle deadline and `ENHANCE_YOUR_CALM` for the frame deadline
  (the peer stalled, as for a connection window it keeps closed), and names the last stream served: no stream is
  served once a deadline passed, so a stream refused or never dispatched is not named.
  - **idle** (`idleTimeout`): armed when `run()` starts, so it covers the preface and the first `SETTINGS`, and
    again by the handler thread that ends the last stream served. Only the dispatch of a stream disarms it: control
    frames do not, so `PING` or `SETTINGS` alone cannot hold a connection. A stream dispatched after the deadline
    passed is not served. A handler thread that fails to start gives its place back at once.
  - **frame** (`readTimeout`): its clock runs only while the frame loop waits for the peer: from the first read
    that waits for the rest of a frame already begun (`Http2FrameReader` runs a hook before it), and, while a
    header block awaits `CONTINUATION`, from the start of each read. It stops as soon as a frame is read, so the
    time the server spends handling a frame never counts, and a header block keeps what it spent across its
    frames; the budget is reset once the frame, or the block, is whole. It applies whether streams are served or
    not.
  - The first review of the fix (reproduced) found the clock stopped only after the frame was handled: a `PING` in
    two TCP segments during a slow download waited for the frame writer to send its ACK, and with `readTimeout`
    300 ms and `writeTimeout` 10 s the connection, and the live download, were cut. `Http2IdleTimeoutTest
    .aSplitFrameWaitingForTheFrameWriterIsNotCut` (GOAWAY after 532,480 of 8 MiB before the change) holds it.
  - The first frame after the preface must be a `SETTINGS` that is not an ACK, or `GOAWAY(PROTOCOL_ERROR)`.
  - An empty `CONTINUATION` frame is charged its 9-byte header against the header block cap
    (`max(4 * S, 64 KiB)`), so a run of about 7,000 of them ends with `GOAWAY(ENHANCE_YOUR_CALM)`. A non-empty
    fragment is charged its own bytes, as before, so the cap boundary `Http2HeaderBlockLimitTest` pins is unchanged
    (charging every frame header moved it, and that test caught it).
- **Design choice**: a stream being served (its handler runs) is never cut by these deadlines, however long
  neither side moves on it: gRPC streaming, SSE and long responses rely on it. The server's own waits on such a
  stream are bounded elsewhere: a body read by `readTimeout` (gRPC exempt), a closed send window and each write by
  `writeTimeout`. A handler that waits on its own, with nothing to read or write, holds the connection as long as
  it waits; `SETTINGS_MAX_CONCURRENT_STREAMS` (100) caps how many such streams one connection holds.
- **Left open**: zero or negative `idleTimeout` disables the idle bound of an HTTP/2 connection that got past its
  first read (a cleartext first read is cut at once, and an HTTP/1.1 connection waiting for a request is closed at
  once); zero or negative `readTimeout` disables the frame bound, and a half frame is then bounded
  only by the idle deadline while no stream is served. The wait after a TLS handshake that negotiated HTTP/1.1, and
  between HTTP/1.1 keep-alive requests over TLS (`HttpConnection.awaitNextRequest` returns at once for a
  non-`SocketChannel`), stay unbounded: a different issue. Read, not reproduced: `HttpRequestParser` reads the rest
  of an HTTP/1.1 request head from the untimed read channel (only the body channel is a `TimedReadChannel`), so a
  head that stops after its first byte looks unbounded on cleartext too. Chappe has no HTTP/1.1 `Upgrade: h2c`, so
  there is no upgrade path to bound.

---

## BUG-20261203-24 — HTTP/1.1 waits no timeout bounded: a request head once started, every wait over TLS, and the 100 Continue write

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-h1-wait-bounds`
- **Module**: `chappe-http` (`HttpConnection`, `TimedReadChannel`), `chappe-core` (`ChappeServer`)
- **Origin**: security review of the HTTP/1.1 waits; the `100 Continue` write, by the review of the first fix
- **Symptom**: a client held a connection and its virtual thread for as long as it liked, in the default configuration.
  - Once the first byte of a request head arrived, the rest of the head was read with no deadline, over plaintext and
    TLS: with `idleTimeout` and `readTimeout` at 1 s, a client sent `G`, stayed silent 30 s, sent the rest and got
    `200 OK`.
  - Over TLS, neither the first read after the handshake nor the wait between two keep-alive requests was bounded by
    `idleTimeout`: a client that completed its handshake and sent nothing was never closed.
- **Minimal repro**: `Http1RequestWaitBoundsTest` (`chappe-tests`). Before the fix, five cases timed out on the
  client's 5 s `SO_TIMEOUT` instead of seeing the server's close: a head stalled after `G` (plaintext and TLS), a head
  dripped one byte every 100 ms against a 500 ms `readTimeout`, a TLS client silent after its handshake, and an idle
  TLS keep-alive connection.
- **Cause**: `HttpRequestParser.parse` read from the connection's raw channel, which nothing timed: only the wait for a
  head's first byte (`awaitNextRequest`) and the body reads (`TimedReadChannel`) armed the watchdog.
  `awaitNextRequest` returned at once on any channel but a `SocketChannel`, so over TLS it bounded nothing, and
  `ChappeServer` read the first request after the handshake itself, with no bound, before the connection started.
- **Fix**: the head is read through a total `TimedReadChannel`: one deadline of `readTimeout`, started when the head's
  first byte is in hand, each read armed with the time left. A bound on each read would not do, as a client sending
  one byte just under it, again and again, would keep the connection for ever. At the deadline the watchdog closes the
  connection, without a response. Bodies keep their bound on each read, so a slow upload that progresses is not cut.
  `awaitNextRequest` bounds the wait by `idleTimeout` on any channel, the `SslHandler` included, and `ChappeServer`
  no longer reads before the HTTP/1.1 connection starts over TLS.
- **Behaviour changes**: a head that takes longer than `readTimeout` from its first byte is cut; a zero or negative
  `readTimeout` disables that bound with the body bound. A zero or negative `idleTimeout` keeps its meaning (the wait
  for a request may be cut at once), now over TLS too.
- **Found in review, fixed with it**: the `100 Continue` was written with a raw channel write, which no timeout
  bounded. A client that pipelines requests with `Expect: 100-continue` and never reads fills the server's send
  buffer; when the stall fell on that write, the connection's thread stayed blocked for good (the review's repro,
  every timeout at 1 s: still blocked after 20 s, over plaintext). `sendContinue` now writes through the
  connection's watchdog, bounded by `writeTimeout` as every other write, over plaintext and TLS: at the deadline the
  connection is closed. `ContinueWriteBoundTest` (`chappe-tests`) parks the write until the channel is closed, so the
  stall falls on the `100 Continue` every time: before the fix, the connection was still blocked after 15 s,
  plaintext and TLS. `100 Continue` is no longer sent to an HTTP/1.0 request, whose expectation RFC 9110 §10.1.1
  says to ignore, nor to a request whose framing says no content follows; both cases were red before the change.
- **Not covered here**: HTTP/2 (BUG-20261203-16). Each read of the cleartext protocol sniff before the connection
  starts (up to six, while the bytes match `PRI * `) is bounded by `idleTimeout` alone, not as a whole.

---

## BUG-20261203-21 — a gzip gRPC message was inflated without a size limit

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-grpc-gzip-limit`
- **Module**: `chappe-http` (`GrpcCallImpl`, `GrpcWebCallImpl`, `GrpcFrameReader`)
- **Origin**: found by a security review
- **Symptom**: the 4 MiB receive limit applied to the length on the wire only. A `grpc-encoding: gzip` message
  was inflated with `GZIPInputStream.readAllBytes()`, so a few KiB could expand to any size on the heap, on each
  of the 100 streams of a connection. It reached every `Router.grpc` route and `Router.grpcWeb` over HTTP/2,
  binary and text. A declared length past the limit ended the call with `INTERNAL`, not `RESOURCE_EXHAUSTED`.
- **Minimal repro**: `Http2GrpcTransportTest` and `Http2GrpcWebTransportTest` (`chappe-tests`): a gzip message
  of 4 MiB + 1 zero bytes reached the handler and the call ended `OK`. Before the fix, 7 new cases were red.
- **Cause**: the limit was checked in `GrpcFrameReader.readMessage` before decompression, never after, and the
  inflation had no bound of its own.
- **Fix**: `gunzip` reads at most 4 MiB, then fails if one more byte follows, so inflation stops at the limit
  (`inflationStopsAtTheLimit`: a stream cut after the limit is refused for its size, not for the cut).
  `GrpcFrameReader` also refuses a longer result of any other decompressor. A message past the limit, declared or
  inflated, ends the call with `RESOURCE_EXHAUSTED` before the handler's read throws, so a handler that catches
  the exception cannot report success.
- **Found in review, fixed with it**:
  - a handler that caught the refusal and read again still got messages until it returned; for a declared oversize,
    the unread payload was parsed as frames, so bytes inside it came out as messages. `GrpcFrameReader` now fails
    every read after such a refusal.
  - about 200,000 empty gzip members in 4 MiB overflowed the stack in the JDK's `GZIPInputStream.read`, which
    recurses once per consecutive empty member (seen on JDK 25). `GzipMessageInputStream` refuses a message past
    64 nested reads (`INTERNAL`). Messages of several members are still read.
- **Not affected**: `chappe-grpc-client` inflates nothing (it asks for `identity` and refuses a compressed
  response), and the HTTP/1.1 gRPC-Web fallback refuses a compressed request message.

---

## BUG-20261203-22 — an HTTP/2 request body could end before its last DATA was read

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-h2-body-eof`
- **Module**: `chappe-http` (`Http2BodyInputStream`)
- **Origin**: `OtlpGrpcTlsTest` (humboldt) failed once on CI, a unary gRPC call
  reaching its handler with no message
- **Symptom**: now and then, a handler read a request body that ended cleanly and was missing its last DATA frames:
  `GrpcCall.receive()` returned `null`, a form or an upload was cut short, and nothing failed.
- **Minimal repro**: `Http2BodyEndOfStreamTest` (`chappe-http`). One test delivers the last DATA frame and
  `END_STREAM` right after the reader found its queue empty, the other cancels a stream its connection still feeds, as
  a gRPC deadline does; both failed before the fix. With two platform threads and no hook, one investigation run on
  one machine lost 3 bodies in 1,300,000; a second run lost none in 1,000,000.
- **Cause**: `ensureBuffer` looked at the queue, then at the `END_STREAM` flag, while the connection thread queues the
  DATA, then sets the flag. Introduced by 57f933c96 (2026-10-10). The empty wake-up buffer of a deadline cancel,
  polled once `END_STREAM` had arrived, also ended the body, whatever was queued behind it.
- **Fix**: the flags are read before the queue, and only an empty queue ends the body or reports the reset. A reader of
  a cancelled stream therefore reads what is queued, within the stream window, before it ends or fails.

---

## BUG-20261203-20 — a WebSocket frame header made the server allocate up to 64 MiB before any payload

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-websocket-allocation`
- **Module**: `chappe-http` (`WebSocketFrameReader`, `WebSocketConnection`, `HttpConnection`), `chappe-api`
  (`WebSocket`); Foy (`WebSocketPeer`, `WebSocketTakeover`, `FoySession`) passes its session limits down
- **Origin**: found by a security review
- **Symptom**: any client that completes a WebSocket handshake, on a native route or a Foy endpoint, sends a
  14-byte frame header declaring a payload of up to 64 MiB and nothing more: the server allocates the whole
  declared length at once, then waits for the payload with no deadline. About 16 silent connections per GiB of
  heap exhaust the memory with a few kilobytes of traffic. Foy's 64 KiB session limit applied only once Chappe had
  reassembled the message, up to 64 MiB.
- **Minimal repro**: `WebSocketFrameReaderTest.aDeclaredLengthAllocatesNothingBeforeThePayloadArrives` (a 48 MiB
  header then EOF: 50,364,920 bytes allocated by the reading thread before the fix, under 1 MiB required);
  end to end, `WebSocketMessageLimitsTest` (`chappe-tests`): a header of 1 MiB + 1 got no answer within 5 s
  (`SocketTimeout`), a continuation past a 1000-byte limit too, and a frame stalled after 100 of its 1000 bytes
  never ended the session, over plaintext and TLS (`Timeout`).
- **Cause**:
  - `WebSocketFrameReader.readFrame` did `new byte[(int) payloadLen]` from the header, capped only by the fixed
    `DEFAULT_MAX_PAYLOAD` (64 MiB) of `WebSocketConnection`, before reading a byte of payload.
  - The read of the payload went through the raw channel: no `readTimeout` once the session was upgraded.
  - No per-connection limit: Foy could only refuse a message after Chappe had assembled it.
- **Fix**:
  - The payload array grows as the bytes arrive: it starts at what the read buffer holds, or 16 KiB, and doubles
    up to the declared length. A header alone costs at most 16 KiB.
  - `WebSocket.maxMessageSize()` / `maxMessageSize(int)` (default methods, default 1 MiB,
    `WebSocket.DEFAULT_MAX_MESSAGE_SIZE`): the limit of a message, all fragments together, checked from each data
    frame's header against what the message has left, so a frame past it is refused with 1009 before its payload.
    A handler raises it in `onOpen`; a negative value is refused, one past `Integer.MAX_VALUE - 8` lowered to it.
    `WebSocketFrameReader(long)` keeps its public behaviour, its limit lowered to `Integer.MAX_VALUE - 8` too
    (a limit above 2 GiB used to overflow the cast to `int`).
    The limit is read once a frame's header arrived, not before the wait for it, so a limit another thread
    raised while the session was idle applies to the next frame
    (`WebSocketMaxMessageSizeTest.aLimitRaisedWhileTheSessionWaitsAppliesToTheNextFrame`: 1009 for a 2 MiB
    message after a raise to 4 MiB, before that).
  - Each read inside a frame, once its first byte arrived, goes through a `TimedReadChannel` bounded by
    `readTimeout`, armed on a second `ConnectionWatchdog` of the WebSocket connection: the first one's read side
    bounds the closing handshake, which another thread may arm while a frame is read. While a fragmented message
    is partly received, the wait for its next frame is bounded the same way: a 900 KiB fragment without FIN then
    silence used to hold the connection and its buffer past 4 × `readTimeout`
    (`WebSocketMessageLimitsTest.aMessageLeftHalfReceivedEndsTheSessionAfterReadTimeout`). The wait between two
    messages stays unbounded. The timeout reads `WebSocket message read timed out after … ms`.
  - A message of one frame is dispatched from the frame's own array, without the two copies it used to take.
  - Foy: `WebSocketPeer.maxMessageSize(int)` (default method, no-op); `FoySession` gives the transport
    `max(binary limit, 3 × text limit)` at the open and at each `setMax*MessageBufferSize`, so no message the
    session accepts is refused by the transport. The setters change their limit and give the bound under one
    lock, so two concurrent setters cannot leave the transport a stale, smaller bound. `WebSocketTakeover`
    ignores the `UnsupportedOperationException` of a `WebSocket` without a settable limit, which would otherwise
    fail the session's open.
- **Memory**: the array of a frame doubles as it fills, so it holds up to about twice the bytes received, three
  times for the moment of the copy; a fragmented message is assembled the same way.
- **Compatibility**: the 64 MiB limit of a native route is now 1 MiB (behaviour change, in `migration.adoc`).
  A Foy session is no longer capped at 64 MiB: very large buffer sizes now let messages that large through.
  API additions only: two default methods and a constant on `WebSocket`, a default method on Foy's
  `WebSocketPeer`, a public constructor of `WebSocketConnection` taking the in-frame channel.
- **Not changed**: no WebSocket client side, no extension (permessage-deflate is not negotiated: RSV bits are a
  protocol error), so no other allocation from a declared length in the WebSocket code. A message under the
  transport bound but past Foy's own limit is still read whole before Foy's 1009 (at most 3 × the text limit).

---

## BUG-20261203-19 — an HTTP/2 client could hold handlers, threads and memory past every limit

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-h2-stream-limits`
- **Module**: `chappe-http` (`Http2Connection`)
- **Origin**: found by a security review; the send window and reset defects were noticed while
  fixing BUG-20261203-15 and only read until this entry reproduced them
- **Symptom**: three denials of service open to any client that reaches an HTTP/2 listener, h2c or TLS, in the
  default configuration:
  - **trailers on an ended stream** — a second `HEADERS` with `END_STREAM` on a stream whose request already
    ended was taken as trailers again, and each one added an end marker to the stream's unbounded body queue for as
    long as the handler ran: 9-byte frames (an empty header block) grow the heap without bound.
  - **a send window that never opens** — a client that sets `SETTINGS_INITIAL_WINDOW_SIZE` to 0, or never
    credits the connection window, gets the response `HEADERS`, then each response thread waits forever in
    `awaitStreamWindow` / `awaitConnectionWindow`, holding its body; 100 streams per connection, any number of
    connections, and `writeTimeout` never fires since nothing is written.
  - **Rapid Reset (CVE-2023-44487) and MadeYouReset (CVE-2025-8671)** — `handleRstStream` and `resetStream`
    drop the stream from the map, so `SETTINGS_MAX_CONCURRENT_STREAMS` stops counting it, while its handler runs
    on: a loop of `HEADERS` + `RST_STREAM`, or of `HEADERS` + a frame the server must reset (here `DATA` on a
    half-closed stream), starts any number of handlers at once. Nothing counted resets.
- **Minimal repro**: `Http2StreamLimitsTest` (`chappe-tests`), every read bounded by a 5 s socket timeout. Before
  the fix (run on the unchanged `Http2Connection` with the final test, 7 of 11 red; the 4 green cases are guards):
  `trailersOnAStreamWhoseRequestEndedResetItWithStreamClosed` and `trailersAfterABodyThatEndedResetTheStream`,
  `Read timed out` (the frame was accepted silently); `aStreamWindowThatNeverOpensResetsTheStreamAfterWriteTimeout`
  and `aConnectionWindowThatNeverOpensEndsTheConnectionAfterWriteTimeout` (`writeTimeout` 500 ms), `Read timed out`;
  `rapidResetRunsNoMoreHandlersThanMaxConcurrentStreams` and `madeYouResetRunsNoMoreHandlersThanMaxConcurrentStreams`,
  "300 handlers ran at once, past SETTINGS_MAX_CONCURRENT_STREAMS" (100 advertised);
  `aSustainedFloodOfResetsEndsTheConnection`, "50 rounds of 100 resets, and the connection lives on". The guards:
  trailers that end a request are served, a window opened 500 bytes every 150 ms is not cut, a streamed response
  with 1.2 s gaps is not cut, three rounds of 100 cancelled streams keep the connection. The heap growth of the trailers was
  not measured: it follows from `Http2Stream.signalEndStream`, which queues one buffer per call.
- **Cause**:
  - `handleHeaders` applied the trailers path to any stream still in the map, without the `remoteEnded` check that
    `handleData` applies.
  - `awaitStreamWindow` and `awaitConnectionWindow` waited on their conditions with no deadline.
  - the concurrency check counted `streams.size()`, and a reset removes the stream from the map before its handler
    ends.
- **Fix**:
  - `HEADERS` on a stream whose request ended is a stream error `STREAM_CLOSED` (RFC 9113 §5.1); its block is still
    decoded for the HPACK context (the test checks a later stream that refers to the dynamic table entry it added).
  - each wait for a closed send window is bounded by `writeTimeout` (none when zero or negative, as for the writes):
    a stream window still closed resets its stream with `CANCEL` and releases its body; a connection window still
    closed ends the connection with `GOAWAY(ENHANCE_YOUR_CALM)` and closes the write channel. Each opening of the
    window starts a new wait, so a slow client that keeps reading is not cut.
  - `Http2Connection` counts the handler threads still running; a new stream is refused (`REFUSED_STREAM`) once
    they reach `SETTINGS_MAX_CONCURRENT_STREAMS`, reset or not. Each reset of a stream still in the map that the
    peer causes (its `RST_STREAM`, or a stream error: `STREAM_CLOSED`, `FLOW_CONTROL_ERROR`, trailers past the header
    list limit) takes a token from a bucket of 400 refilled at 100 per second; an empty bucket ends the connection
    with `GOAWAY(ENHANCE_YOUR_CALM)`. Refused streams, the server's own resets (`NO_ERROR` after an early response,
    `INTERNAL_ERROR`, `CANCEL` past `maxRequestSize` or a stalled window) do not count.
  - Not configurable: `ServerConfig` is a record, and a new component would break its binary compatibility. The
    window bound reuses `writeTimeout`; the reset budget is two constants of `Http2Connection`.
- **Review follow-up** (same change), each first red:
  - a stream reset before its handler thread runs skipped nothing: the whole handler ran. `dispatchStream` and
    `rejectHeaderList` now end such a stream at once; the thread still gives its place back.
    `Http2ResetStreamGuardsTest.aStreamCancelledBeforeItsThreadRunsSkipsTheHandler` (`chappe-http`): 1 handler
    invocation before, 0 after.
  - a cancel woke only the stream's own condition, so a sender parked on the connection window stayed there until
    `writeTimeout`: a gRPC deadline then ended the call at `writeTimeout`, not at its deadline. A sender now
    registers a cancel listener on its stream before it parks (`Http2Stream.onCancel`). Once woken, the failed send
    made the call runner race the watchdog, and the runner won with `INTERNAL` in 5 runs of 5: a handler that fails
    past its deadline now completes the call with `DEADLINE_EXCEEDED`. `aCancelWakesASenderParkedOnTheConnectionWindow`
    (still parked 2 s after the cancel, before) and `Http2StreamLimitsTest.aGrpcDeadlineEndsACallParkedOnTheConnectionWindow`
    (`Read timed out`, then `grpc-status` 13 with the wake alone). The watchdog still waits for the call's lock
    while a send holds it in a socket write that does not progress: the trailers need the frame writer that write
    holds (HPACK order), so they could not go out sooner anyway; `writeTimeout` then closes the connection.
  - after this endpoint reset a gRPC stream (a stalled window) or the peer did, the call runner completed the call
    and its headers or trailers went out on the reset stream (RFC 9113 §5.1). `Http2Stream.isReset()` (`RST_STREAM`
    sent or received) now refuses `writeResponseHeaders` and `writeTrailers` before the HPACK encoding, and every
    `DATA` write under the frame writer's lock (`Http2FrameWriter.writeData(Http2Stream, ...)`, package-private).
    `aGrpcCallResetForAStalledWindowSendsNoTrailers`, `aGrpcCallThePeerResetSendsNothing`,
    `aGrpcWebCallThePeerResetSendsNothing` (a HEADERS frame on the reset stream, before) and the two `chappe-http`
    cases on `writeTrailers` and an empty final `DATA`.
  - the connection-window wait restarted only when its own stream got the window: ten responses sharing a window
    opened 100 bytes every 150 ms (`writeTimeout` 500 ms) ended in `GOAWAY(ENHANCE_YOUR_CALM)` after 300 bytes. Any
    connection `WINDOW_UPDATE` now restarts every waiter's timer.
    `aConnectionWindowSharedByManyStreamsIsNotCutWhileItProgresses`.
- **Left open**: a handler that ignores the reset of its stream still holds its place until it returns. A client
  that opens its window one byte just before each `writeTimeout` holds a response thread indefinitely (the
  bound is per wait, by design, as for socket writes). Since any connection `WINDOW_UPDATE` restarts every waiter's
  timer, one 1-byte connection update per `writeTimeout` keeps all the senders of a connection alive. BUG-20261203-16
  (no idle bound on an HTTP/2 connection) is untouched. The test of the reset budget accepts the end of the connection without the `GOAWAY` frame: the server
  closes with frames of the flood unread, and its TCP reset may discard the `GOAWAY` before the client reads it.

## BUG-20261203-17 — `SslHandler` loops that never block: an oversized record, a refused renegotiation

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-tls-handshake-spin`
- **Module**: `chappe-http` (`SslHandler`)
- **Origin**: found by a security review; the review of the fix found the
  renegotiation case, which `main` has too
- **Symptom**: two spins of a connection's thread at 100 % of a carrier thread. Enough of them hold every carrier
  thread, the deadline watchdogs included.
  - **oversized record** — a client that reaches a TLS listener sends one record header declaring 20,000 bytes,
    then at least 16,704 bytes of it. The handshake spins, before any certificate is checked, until the handshake
    deadline (`idleTimeout`) closes the socket; with `doHandshake()` and no deadline, forever. A peer that
    legitimately sends a handshake record longer than 16,709 bytes, which the JDK accepts, was never served either.
  - **refused renegotiation** — on a TLS 1.2 connection the client starts a new handshake. The read refuses it, and
    every later write spins forever holding `writeLock`, so `close()` cannot stop it, even once the client is gone:
    on HTTP/1.1 the error response to the body read the refusal failed, on HTTP/2 or WebSocket any writer running
    at the time.
- **Minimal repro**:
  - `TlsOversizedRecordTest` (`chappe-tests`). Before the fix, 4 of 12 red:
    `aWholeOversizedHandshakeRecordEndsTheHandshake` (the handshake still RUNNABLE after 5 s),
    `aPartialOversizedHandshakeRecordParksTheHandshake` (10 samples of the handshake thread, all RUNNABLE), and
    `aClientHelloInOneLargeRecordIsServed` for TLS 1.2 and 1.3 (a proxy joins the client's 20 KB ClientHello into
    one record; `Read timed out`). The 8 application data cases were green before the fix: see the cause.
  - `TlsRefusedRenegotiationWriteTest` (`chappe-tests`). Before the fix, 2 of 2 red:
    `theWriteAfterARefusedRenegotiationEnds` and `aConcurrentWriterEndsWhenTheReaderRefusesARenegotiation`, the
    write still running after 5 s.
- **Cause (refused renegotiation)**: `readInternal` refuses the renegotiation before it runs the engine's delegated
  tasks. The task stays pending, and from then on the engine answers every wrap with `OK`, 0 bytes consumed, 0
  produced, `NEED_TASK`. `writeInternal` looped on that result while it held `writeLock`, and never touched the
  socket, so closing the socket did not stop the loop either.
- **Fix (refused renegotiation)**: the refusal closes the engine's outbound side before it throws, so a writer gets
  `CLOSED`, then `ClosedChannelException`. In depth, `writeInternal` no longer loops at once on a wrap that consumed
  and produced nothing: `FINISHED` (reported once) retries; `NEED_TASK`, which a concurrent writer can see during a
  TLS 1.3 KeyUpdate until the reading thread runs its task, parks 1 ms, retries, and fails once the socket is
  closed; any other status fails the write.
- **Cause (oversized record)**: `netInBuffer` was allocated once at the engine's initial packet size (16,709 bytes) and never grown.
  For a record longer than that and no longer than 33,093 bytes, the JDK's `SSLEngine` enlarges the session's
  packet size ("large fragments", `SSLSessionImpl.expandBufferSizes`) and answers `BUFFER_UNDERFLOW`, expecting the
  caller to enlarge its buffer. `handshakeUnwrap` read into the full buffer, the read returned 0 without blocking,
  and the loop went round again. `readInternal` had the same loop after the handshake, but there the JDK 25 engine
  throws `SSLProtocolException: Input record too big` first, as the negotiated session's maximum packet size is
  fixed; checked by the application data cases of the test, on TLS 1.2 and 1.3.
- **Fix (oversized record)**: every unwrap and wrap of `SslHandler` follows the engine's sizes, as the `SSLEngine`
  contract asks.
  Before reading into a full `netInBuffer`, the buffer is replaced by one of the session's packet size; when that
  size is no larger, the record cannot fit and the connection fails with an `SSLException`. A `BUFFER_OVERFLOW`
  replaces `appInBuffer` (application size) or `netOutBuffer` (packet size) the same way, then retries, instead of
  failing the connection (the handshake's wraps overflowed once a large record had enlarged the session). The
  engine bounds the growth: a buffer never exceeds 33,093 bytes. In depth: a wrap asked for by `NEED_WRAP` that
  produces nothing while the engine still asks for one fails, so neither the handshake loop nor the post-handshake
  loop (`handlePostUnwrap`, which ignored the wrap's result) can turn on it.
- **Sibling paths checked** by reading the code and the JDK 25 `SSLEngineImpl`. That engine answers `OK` with
  nothing done only for `NEED_TASK`, for `NEED_WRAP` on an unwrap, for `NEED_UNWRAP` before the first handshake,
  and once for `FINISHED`. Each loop handles those results as follows:
  - The handshake loop sends `NEED_TASK` to the tasks, `NEED_WRAP` to a wrap and `NEED_UNWRAP` to a read, and its
    deadline bounds it.
  - `readInternal` sends `NEED_TASK` and `NEED_WRAP` to `handlePostUnwrap`, which runs the tasks and wraps.
  - The close paths (`close`, `closeNotifyAndDrain`, the alert of a rejected handshake) wrap once each, or at most 4
    times, and write with a bound.
  - `LingeringClose` clears its buffer before every read.
  - `chappe-grpc-client` uses an `SSLSocket`, whose buffers and tasks the JDK manages.
  - `NEED_UNWRAP_AGAIN` is DTLS only.

## BUG-20261203-15 — an HTTP/2 peer's SETTINGS could leave a server thread spinning forever

- **Date**: 2026-12-03
- **Status**: FIXED on `fix/chappe-h2-settings-limits`
- **Module**: `chappe-http` (`Http2Connection`, `Http2FrameReader`, `Http2Settings`); `chappe-grpc-client`
  (`ClientConnection.onSettings`, which now relies on `Http2Settings`)
- **Origin**: found by a security review
- **Symptom**: three denials of service open to any client that reaches an HTTP/2 listener, h2c or TLS:
  - **frame size** — a client sends `SETTINGS_MAX_FRAME_SIZE` 1 MiB, then any frame longer than 16,384 bytes:
    the connection's thread spins at 100 % of a core forever and the connection is never served nor closed.
  - **`SETTINGS_MAX_FRAME_SIZE` out of range** — 0, or 2^31 and more: every response with a body sends its
    `HEADERS`, then each response thread spins forever in the flow-control wait, one core per response.
  - **the other values** — `SETTINGS_INITIAL_WINDOW_SIZE` above 2^31-1 was stored negative, and a change that
    took a stream window past 2^31-1 wrapped around in an `int` (the response then stalled), while a legal change
    leaving a window between 2^30 and 2^31-1 reset the stream; `SETTINGS_ENABLE_PUSH` 2 and up was accepted.
- **Minimal repro**: `Http2PeerSettingsLimitsTest` (`chappe-tests`), every read bounded by a 5 s socket timeout.
  Before the fix: `aFramePastTheAdvertisedMaxFrameSizeIsAFrameSizeError` and its `DATA` twin, `Read timed out`;
  `aBrokenMaxFrameSizeDoesNotStallAResponseUnderWay` (0 and 2^31), "the server stalled: stream 1 never ended";
  `aMaxFrameSizeOutOfRangeIsAProtocolError` (6 values), `anInitialWindowSizeAbove2To31Minus1IsAFlowControlError`
  and `anEnablePushOtherThan0Or1IsAProtocolError`, "the server acknowledged SETTINGS it must refuse";
  `aWindowSizeChangeThatOverflowsAStreamWindowIsAFlowControlError` and
  `aWindowSizeChangeWithinTheMaximumKeepsTheStream`, `Read timed out`. 16 of 19 red; the 3 green cases guard the
  accepted bounds. `Http2FrameReaderProgressTest` (`chappe-http`): both cases timed out after 5 s.
- **Cause**:
  - `Http2Connection.frameLoop` read frames against `remoteSettings.maxFrameSize()`, the size the *client*
    accepts, instead of the 16,384 the server advertised (RFC 9113 §4.2). A frame between 16,384 and the client's
    value passed the check, and `Http2FrameReader.ensureReadable` waited for more bytes than its 16 KiB buffer
    holds: `compact()` on a full buffer, a read that returns 0 at once, again.
  - `Http2Settings.applyFrom` stored every value as is (RFC 9113 §6.5.2 gives ranges). With a max frame size of 0
    or a negative `int`, `waitForSendWindow` computed `allowed <= 0` with both windows open: it neither returned
    nor parked.
  - `handleSettings` added the window delta in an `int` and compared it to `Integer.MAX_VALUE / 2`.
- **Fix**: frames are read against `localSettings.maxFrameSize()`. `Http2Settings.applyFrom` throws a connection
  error for a value out of its range: `PROTOCOL_ERROR` for `ENABLE_PUSH` other than 0/1 and `MAX_FRAME_SIZE`
  outside 2^14..2^24-1, `FLOW_CONTROL_ERROR` for `INITIAL_WINDOW_SIZE` above 2^31-1, as the gRPC client already
  checked (its duplicate checks are gone). The window delta is computed in a `long`, and a window past 2^31-1 is
  a connection error `FLOW_CONTROL_ERROR` (§6.9.2). In depth: `ensureReadable` throws `FRAME_SIZE_ERROR` for a
  frame its buffer cannot hold and fails a read that returns no byte into room; `waitForSendWindow` sends, parks
  or throws on every turn. Sibling paths checked: there is no `Upgrade: h2c` (no `HTTP2-Settings` header), no
  WebSocket over HTTP/2 (RFC 8441); gRPC and gRPC-Web send through `sendDataChunked`, fixed with it; `CONTINUATION`
  frames go through the same reader and size check; the WebSocket frame reader never needs more than 8 bytes in
  its buffer at once.

## BUG-20261203-16 — `idleTimeout` does not bound an HTTP/2 connection

- **Date**: 2026-12-03
- **Status**: FIXED by BUG-20261203-23 on `fix/chappe-h2-idle-timeout`, for HTTP/2; the TLS HTTP/1.1 wait it
  names below stays open, outside this entry
- **Module**: `chappe-http` (`Http2Connection`), `chappe-core` (`ChappeServer`)
- **Origin**: found by a security review (reported with the defects of BUG-20261203-15)
- **Symptom**: a client that opens an HTTP/2 connection (h2c: `PRI * ` and nothing more; TLS: the handshake with
  ALPN `h2`, then nothing) holds the connection, its virtual thread and two pooled 16 KiB buffers until it closes
  it. `ServerConfig.idleTimeout` bounds only the first read of a cleartext connection and the TLS handshake; the
  rest of the preface and the frame loop read with no deadline.
- **Minimal repro**: not written. Connect, send `PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n` and an empty `SETTINGS`, then wait
  past `idleTimeout`: the connection stays open.
- **Cause**: `Http2FrameReader.ensureReadable` reads the channel directly; `ConnectionWatchdog` is used by
  `HttpConnection` only (package-private to `io.vidocq.chappe.http`).
- **What a fix takes**: the bound cannot be "no frame for `idleTimeout`", or a gRPC streaming call or an SSE
  response that pauses longer than it would be cut. The sound rule is "no open stream and no frame for
  `idleTimeout`": the frame loop arms the read deadline only while no stream is open, and the thread that closes
  the last stream arms it while the loop is already blocked in an unbounded read, which `ConnectionWatchdog` does
  not allow today (one armed wait per side, armed by the reading thread). It also needs the TLS path, where
  `HttpConnection` itself leaves the keep-alive wait unbounded. Not a contained change: left for its own pull request.

## BUG-20261130-11 — `chappe-build.properties` names the main checkout's commit in a jar built from a linked worktree

- **Date**: 2026-11-30
- **Status**: FIXED on `fix/chappe-build-identity`
- **Module**: `chappe-api` (`chappe-build.properties`, read by `BuildInfo`)
- **Symptom**: a `chappe-api` jar built from a linked worktree (`git worktree add`, the mani layout) gives
  `chappe.git.commit` the main checkout's commit, so `BuildInfo.gitCommit()` and the `Server` header (with
  `exposeBuildInfo`) name a commit the classes were not built from.
- **Minimal reproduction**: from a worktree at `0a47cb7b` whose main checkout is at `461025e3`,
  `./mvnw -pl vidocq-components/vidocq-components-transport/chappe/chappe-api -am process-resources`, then
  `target/classes/chappe-build.properties` reads `chappe.git.commit=461025e3`.
- **Cause**: `chappe-api/pom.xml` ran its own `git-commit-id-maven-plugin` 9.0.1, which follows a worktree's
  `.git` file back to the main repository: Vidocq/vidocq#713, fixed for the build identity of `vidocq-parent`.
- **Fix**: `chappe-api` drops its git-commit-id execution and filters the properties that
  `vidocq-build-info-maven-plugin`, bound by `vidocq-parent` at `initialize`, sets: `git.commit.id.abbrev`
  and `git.dirty` (`unknown` when the plugin cannot tell, CI leaving the flag out). `BuildPropertiesCommitTest`
  compares the filtered commit with `git rev-parse --short=8 HEAD` of the checkout the build ran in (red from a
  worktree before the fix: `expected <0a47cb7b> but was <461025e3>`).

## BUG-20261123-55 — `logging.level` of the CLI's YAML was read and never applied

- **Date**: 2026-11-23
- **Status**: FIXED in `02412c212`
- **Module**: `chappe-cli` (`ChappeConfig.Logging`)
- **Symptom**: `logging.level: DEBUG` (or `WARNING`, `OFF`) in the file given to `chappe serve --config` changes
  nothing: the server's loggers keep the JDK's levels. The CLI README and the reference page list the key in the
  YAML schema; the documentation site's `chappe-config.yml` sets `level: INFO`.
- **Minimal repro**: `ChappeConfig.from(YamlReader.parse("logging:\n  level: DEBUG\n"))` keeps `"DEBUG"` in
  `logging().level()`, and no code reads `level()` (`grep -rn "level()" chappe-cli/src/main` finds nothing).
- **Cause**: `ChappeConfig.parseLogging` read the key into `Logging.level`; neither `ServeCommand` nor `Main` used it.
- **Fix**: removed from the parsing and the documented schema. `System.Logger` has no API to set a level: applying
  one would bind the CLI to `java.util.logging` (a new `requires java.logging`) and replace the console handler the
  JDK configures, which `JAVA_OPTS=-Djava.util.logging.config.file=...` already does through the wrapper script. A
  file that still carries `level` loads, the key ignored like any key the CLI does not know
  (`ChappeConfigTest.aLoggingLevelKeyIsAcceptedAndIgnored`). No behaviour of the CLI changed, so no test was red
  at runtime: the new test did not compile against the old `Logging(String, Boolean)`.

## BUG-20261123-54 — `chappe serve --help` printed its text in French

- **Date**: 2026-11-23
- **Status**: FIXED in `02412c212`
- **Module**: `chappe-cli` (`CliArgs.HELP_TEXT`)
- **Symptom**: `chappe serve --help` (and the help printed after a wrong flag) describes every flag in French
  ("sert un répertoire statique", "Chemin du fichier YAML", ...), one line in English. English is the project's
  language.
- **Minimal repro**: `CliArgsTest.helpTextIsInEnglishAndNamesEveryFlag`, red before the fix.
- **Cause**: the help text predates the English-only rule and no test read it.
- **Fix**: translated; the test checks the first line, the absence of the French words and every flag.

## BUG-20261123-53 — `chappe serve --access-log` did not write on standard output

- **Date**: 2026-11-23
- **Status**: FIXED in `02412c212`
- **Module**: `chappe-cli` (`ServeCommand.buildHandler`)
- **Symptom**: the CLI help, its README and the reference page say `--access-log` writes one Apache CLF line per
  request on stdout, for Docker or Portainer to collect. The lines went to the `io.vidocq.chappe.access`
  `System.Logger`: with the JDK's default configuration, on stderr, each one after a header line naming the date
  and the class; nothing on stdout.
- **Minimal repro**: `ServeCommandTest.accessLogLinesGoToStandardOutput` (`--access-log`, one `GET`, `System.out`
  captured): standard output empty before the fix.
- **Cause**: `Filter.accessLog()` moved its default sink from stdout to the system logger, so that an embedding
  application configures it (its Javadoc names `accessLog(System.out::println)` for the stdout convention); the CLI
  kept calling `Filter.accessLog()`.
- **Fix**: the CLI, a standalone static file server whose output a container runtime collects, calls
  `Filter.accessLog(System.out::println)`. The library default (`Filter.accessLog()` on the system logger) is
  unchanged; the reference page says which sink each one uses.

## CHAPPE-061 — a class loader that served a class path file is kept for the life of the JVM

- **Date**: 2026-11-16
- **Status**: FIXED on `fix/static-index-keeps-loader`
- **Module**: `chappe-api` (`StaticFileHandler`)
- **Symptom**: a host that replaces its application class loader while Chappe's classes stay loaded keeps every
  loader it replaced, once a `StaticFileHandler` served one class path file through it. The Vidocq dev mode does
  that at each hot reload: with a static mount on the class path (`vidocq.http.mount.<name>.classpath`) and one
  page served per boot, 6 application layers are alive after 5 reloads, where one is expected. Found by the
  reload-leak guard of Vidocq/vidocq#631, by elimination: the same reloads without a request to the static mount
  leave one layer.
- **Minimal repro**:
  ```
  loader = new URLClassLoader(...)                   // holds static/app.js
  StaticFileHandler.builder().addClasspath(loader, "static").build().handle(GET /app.js)
  drop the handler and the loader, run the collector
  -> the loader is still reachable                   // with or without META-INF/chappe-static-index.properties
  ```
- **Cause**: `StaticFileHandler.StaticIndex.PER_LOADER`, a static `ConcurrentHashMap<ClassLoader, Map<...>>` that
  cached the index of each loader. Every class path lookup went through it, so the first request put the loader
  in as a key, and nothing ever removed one. Listed as a latent leak on 2026-11-02 (vidocq-workspace#40, item 26),
  not measured then.
- **Fix**: no static. Each classpath source owns the index of its loader (`StaticIndex`, read at the source's
  first lookup), so the index goes with the handler. Two sources on one loader each read the index file once.
  `StaticFileHandlerIndexTest.aDroppedHandlerDoesNotKeepItsClassLoader` (red, then green, with and without an
  index file).

---

## CHAPPE-060 — a WebSocket cannot be cut while a send is blocked on a peer that does not read

- **Date**: 2026-11-15
- **Status**: FIXED on `fix/websocket-parked-items`
- **Module**: `chappe-api` (`WebSocket`), `chappe-http` (`ws/WebSocketConnection`, `ws/WebSocketChannels`,
  `SslHandler`, `HttpConnection`)
- **Symptom**: a peer that stops reading fills the socket buffers, and a send to it blocks while it holds the
  connection's write lock. `close()` needs that lock, so it blocks too, and nothing in the API ends the
  connection: it stays open, with the threads parked on it, until the peer reads, `writeTimeout` (30 s by
  default) cuts the write, or the TCP connection dies. Foy closes a WebSocket at undeploy with a 1001 Close on a
  virtual thread of its own, waits 2 s for it, then goes on: past that point the connection outlives the
  application.
- **Minimal repro**:
  ```
  handler.onOpen: send 64 KiB frames in a loop       // the client completed the handshake and reads nothing
  -> a send blocks once the socket buffers are full
  another thread: ws.close(1001, "")                 // blocks on the write lock the send holds
  -> nothing ends the connection: no API cuts it
  ```
- **Cause**: the API had no way to cut a connection; `close` writes the Close frame under the write lock, which
  the blocked send holds for as long as the peer does not read. Over TLS, closing the connection's `SslHandler`
  is not at once either: `SslHandler.close()` waits up to 100 ms for its own write lock, which the blocked send
  holds as well, and when that lock is free it writes a close_notify bounded only by `writeTimeout`.
- **Fix**: `WebSocket.abort()` marks the connection closed and closes the socket without taking the write lock,
  without a Close frame and, over TLS, without a close_notify (`SslHandler.abort()`, which `HttpConnection` hands
  to the session as `WebSocketChannels.abortCloseable`). The blocked send fails with an `IOException`, and so do
  the sends queued behind it or made afterwards (their data is lost); a `close()` queued, cut in its own write or
  made afterwards does nothing and does not throw. The read loop ends, and `onClose` reports 1006 once, unless
  the peer's Close had already arrived; the read the abort cuts is not reported to `onError`. A failed `onOpen`
  keeps its rule: `onError`, no `onClose`. `WebSocketAbortTest` (plaintext and TLS, the send on the connection's
  thread or on its own), `WebSocketCloseRaceTest`, `TlsCloseBoundTest.abortDoesNotWaitForTheCloseNotify`.

---

## CHAPPE-059 — the WebSocket origin refusal WARNING names a Java API instead of the configured setting

- **Date**: 2026-11-14
- **Status**: FIXED on `fix/websocket-origin-setting-name`
- **Module**: `chappe-api` (`WebSocketOrigins`, `DefaultRouterBuilder`)
- **Symptom**: a handshake from a foreign origin is refused with `403` and a `WARNING` ending in
  `not allowed by Router.Builder.webSocketOrigins`. A Vidocq user, who sets `vidocq.websocket.allowed-origins`,
  or an embedder that reads origins from its own configuration, is sent to a Java API they never call.
- **Minimal repro**:
  ```
  Router.builder().webSocket("/ws", handler)
        .webSocketOrigins(WebSocketOrigins.parse(config.get("app.ws.origins"))).build();
  // handshake with Origin: http://evil.example
  -> WARNING ... not allowed by Router.Builder.webSocketOrigins   (the key to change is app.ws.origins)
  ```
- **Cause**: the message text was fixed in `DefaultRouterBuilder`; the policy did not know where it came from.
- **Fix**: `WebSocketOrigins.configuredBy(String)` returns the same policy carrying the name of its setting, and
  the `WARNING` ends with `not allowed by <setting>`. The default name is unchanged, so existing callers see the
  same message. `WebSocketOriginsTest`, `WebSocketOriginTest.theWarningNamesTheSettingTheOriginsWereConfiguredBy`.

---

## CHAPPE-058 — a WebSocket data frame can follow the Close frame

- **Date**: 2026-11-14
- **Status**: FIXED on `feat/websocket`
- **Module**: `chappe-http` (`ws/WebSocketConnection`)
- **Symptom**: a `sendText` or `sendBinary` that races a `close()` from another thread can write its data frame
  after the Close frame. RFC 6455 §5.5.1 forbids any data frame after the Close frame. Pre-existing; Foy's
  timer-driven closes (idle and send timeouts) racing its async sender make it reachable.
- **Minimal repro**:
  ```
  thread 1: ws.close(1000, "bye")   // holds writeLock while the Close frame is written, closeSent still false
  thread 2: ws.sendText("late")     // passes checkOpen(), then waits for writeLock
  -> the wire holds the Close frame, then the text frame; sendText returns normally
  ```
- **Cause**: `checkOpen()` runs outside `writeLock`, so a send that passed it before `close()` took the lock
  writes its frame once `close()` releases it.
- **Fix**: `sendText` and `sendBinary` write through `sendData`, which checks `closeSent` again inside the
  `writeLocked` task and throws `IOException("WebSocket closed")`.
  `WebSocketCloseRaceTest.aDataSendRacingACloseNeverWritesAfterTheCloseFrame`.

---

## CHAPPE-057 — native WebSocket routes accept a `Sec-WebSocket-Key` that does not decode to 16 bytes

- **Date**: 2026-11-14
- **Status**: FIXED on `feat/websocket`
- **Module**: `chappe-api` (`DefaultRouterBuilder.webSocket`)
- **Symptom**: a handshake on a `Router.Builder.webSocket` route whose `Sec-WebSocket-Key` is not the base64
  encoding of 16 bytes (`abc`, or the base64 of 15 bytes) gets `101 Switching Protocols`. RFC 6455 §4.2.1 says
  the key, decoded, is 16 bytes long, and a handshake that breaks it gets `400 Bad Request`.
- **Minimal repro**:
  ```
  server: Router.builder().webSocket("/ws", new WebSocketHandler() {})
  client: GET /ws HTTP/1.1, Upgrade: websocket, Connection: Upgrade, Sec-WebSocket-Version: 13,
          Sec-WebSocket-Key: abc
  -> 101 Switching Protocols instead of 400
  ```
- **Cause**: the route checks only that the key is present and not blank.
- **Fix**: after the version check, the route base64-decodes the key and answers `400` unless it gives 16
  bytes; the origin check (`Router.Builder.webSocketOrigins`) comes after it.
  `WebSocketOriginTest.aKeyThatIsNot16BytesGets400`.

---

## CHAPPE-056 — after a server-initiated Close, the read loop waits for the peer's Close without limit

- **Date**: 2026-11-14
- **Status**: FIXED on `feat/websocket`
- **Module**: `chappe-http` (`ws/WebSocketConnection`, `HttpConnection.runWebSocket`)
- **Symptom**: once the server sent a Close frame, a peer that never answers with its own Close keeps the
  connection, its thread and its `WebSocketConnection` alive for ever: nothing bounds the wait, the read loop
  blocks on the raw channel and `ServerConfig.readTimeout` is not armed during a WebSocket.
- **Minimal repro**:
  ```
  server: Server.builder().port(0).readTimeout(Duration.ofSeconds(1)), a WebSocket route whose onOpen calls
          ws.close(1000, "bye")
  client: a raw socket that completes the handshake, reads the Close frame and never answers
  -> onClose never fires and the connection never closes, instead of 1006 and an EOF after 1 s
  ```
- **Cause**: `WebSocketConnection.readLoop` ends on the peer's Close, EOF or an I/O error only, and
  `HttpConnection.runWebSocket` arms no read deadline.
- **Fix**: `WebSocketConnection` takes an `onCloseSent` hook, run right after `closeSent = true`;
  `runWebSocket` passes one that arms the watchdog's read slot for `readTimeout` from then (nothing when
  `readTimeout` is zero or negative). At the deadline the watchdog closes the connection and the read loop
  reports `1006`. `WebSocketTimeoutsTest.aServerCloseWithoutThePeersCloseEndsAfterReadTimeout`.

---

## CHAPPE-055 — a WebSocket write to a peer that stopped reading blocks without limit

- **Date**: 2026-11-14
- **Status**: FIXED on `feat/websocket`
- **Module**: `chappe-http` (`ws/WebSocketConnection`, `ws/WebSocketFrameWriter`, `HttpConnection.runWebSocket`)
- **Symptom**: a WebSocket frame write to a peer that stopped reading blocks without limit while holding
  `writeLock`, so `close()` and the auto-PONG block behind it; the `101 Switching Protocols` write is unbounded
  too. `ServerConfig.writeTimeout` bounds every HTTP/1.1 and HTTP/2 response write, but no WebSocket write.
- **Minimal repro**:
  ```
  server: Server.builder().port(0).writeTimeout(Duration.ofSeconds(1)), a WebSocket route whose onOpen
          loops ws.sendBinary(64 KiB) until it throws
  client: a raw socket with a 4096-byte receive buffer that completes the handshake and never reads
  -> sendBinary blocks forever instead of failing after 1 s; ws.close(1001, "") from another thread blocks
     behind it
  ```
- **Cause**: `HttpConnection.runWebSocket` hands the raw `writeChannel` to `WebSocketHandshake.writeResponse` and
  to `WebSocketConnection`; `WebSocketFrameWriter.flush` loops `channel.write(buf)` with no deadline, and
  `WebSocketConnection.writeLocked` holds `writeLock` across it.
- **Fix**: `runWebSocket` wraps `writeChannel` once in `TimedWriteChannel`, which sends each write through the
  connection's `ConnectionWatchdog.write` bounded by `writeTimeout` (no bound when it is zero or negative), and
  hands it to the `101` write and to `WebSocketConnection`. The bound is per slice of progress: each write hands
  the channel at most 16 KiB, and the frame writer loops until the frame is out. A bound on a whole frame would
  cut a large frame over TLS, where `SslHandler.write` returns only once all it was given is on the wire, although
  the peer keeps reading. At the deadline the watchdog closes the connection: the stalled write fails,
  `writeLock` is released, a `close()` waiting for it fails at once on the closed connection, and the read loop
  reports `1006` to `onClose`. `WebSocketTimeoutsTest.aPeerThatStopsReadingIsCutByWriteTimeout` (plaintext and
  TLS), `WebSocketTimeoutsTest.closeDoesNotBlockBehindAStalledWrite`,
  `WebSocketTimeoutsTest.aSlowButSteadyPeerGetsALargeFrameWholeOverTls`.

---

## CHAPPE-054 — an `Error` thrown by a handler ends the connection without a response

- **Date**: 2026-11-14
- **Status**: FIXED on `fix/handler-error-500`
- **Module**: `chappe-http` (`HttpConnection.dispatch`, `Http2Connection.invokeHandler`, `grpc/GrpcCallRunner`),
  `chappe-api` (`DefaultRouterBuilder`, gRPC-Web)
- **Symptom**: a Vidocq application whose bean class was not processed by `vidocq:generate` throws
  `NoSuchMethodError: 'void ...BookResource.<init>(io.vidocq.vauban.api.ProxyLink)'` in its REST handler. `GET /books`
  closes the connection without a response (`UND_ERR_SOCKET` on a Node client) instead of a `500`; the error is
  printed as `Exception in thread ""` on the standard error, no line in the log. Other routes keep answering.
  Reported by the Vidocq tutorial verification session.
- **Minimal repro**: a route `_ -> { throw new NoSuchMethodError("x"); }`, then `GET` it over HTTP/1.1 or HTTP/2:
  _HTTP/1.1 header parser received no bytes_ (`HandlerFailureTest`).
- **Cause**: the dispatch caught `Exception` only. An `Error` went past it and ended the virtual thread of the
  connection (HTTP/1.1) or of the stream (HTTP/2, gRPC), and the uncaught-exception handler printed it. A failed
  exception was answered `500` but never logged.
- **Fix**: the dispatch catches `Exception | LinkageError | AssertionError | StackOverflowError`, answers `500` and
  logs it at `WARNING` with its stack trace; a gRPC call ends `INTERNAL`, as on an exception. An error of the virtual machine itself
  (`OutOfMemoryError`, `InternalError`) still goes on. `HandlerFailureTest`, `Http2GrpcTransportTest`.

## CHAPPE-053 — a YAML block list whose first item is a bare dash is rejected

- **Date**: 2026-10-23
- **Status**: FIXED on `refactor/zero-issues-4` (Vidocq/vidocq#285)
- **Module**: `chappe-cli` (`yaml/YamlReader`)
- **Symptom**: a block list item written as a bare `-`, its value being the indented block below it, parses
  everywhere except as the first item of a list: there the document fails with
  `YAML error at 2:3 — missing ':' separator in map entry`.
- **Minimal repro**:
  ```
  YamlReader.parse("items:\n  -\n    - x\n  - y\n");
  ```
- **Cause**: the list loop accepted `- ` and a bare `-` as items, but the code choosing the type of an indented
  block only recognized `- `: a block opening with a bare `-` was parsed as a map.
- **Fix**: one `isListItem` test serves the list loop, the block type and the map's "list item not expected here"
  check (a bare `-` in a map now gets that message instead of "missing ':' separator").
  `YamlReaderTest.blockListMayStartWithABareDash`.

---

## CHAPPE-052 — YAML lines indented less than the first line are silently dropped

- **Date**: 2026-10-23
- **Status**: FIXED on `refactor/zero-issues-4` (Vidocq/vidocq#285)
- **Module**: `chappe-cli` (`yaml/YamlReader`)
- **Symptom**: when the first line of a `chappe serve` configuration file is indented, the first line indented
  less than it ends the document: that line and every line after it are ignored, with no error, so whole
  sections (`static`, `headers`) can be lost.
- **Minimal repro**:
  ```
  YamlReader.parse("  a: 1\nb: 2\n");   // returned {a=1}
  ```
- **Cause**: `parse` read the root map at the first line's indentation and returned it without checking that
  the cursor had reached the end; a dedent is the only thing that stops the root map early.
- **Fix**: `parse` rejects the remaining line with `unexpected indentation (expected <first>, got <n>)` and its
  line and column. `YamlReaderTest.lineIndentedLessThanTheFirstOneIsRejected`.

---

## CHAPPE-047 — the `host` header taken from an HTTP/2 `:authority` was lost

- **Date**: 2026-10-23
- **Status**: FIXED on `refactor/zero-issues-2` (`Http2AuthorityHostTest`)
- **Module**: `chappe-http` (`h2/Http2Connection.extractPseudoHeaders`)
- **Symptom**: over HTTP/2, `req.header("Host")` was empty and `req.uri()` had no authority, for a client
  that sends `:authority` and no `host` field, as RFC 9113 §8.3.1 asks (the JDK `HttpClient`, curl,
  browsers). A router dispatching on `Host`, as the "Virtual hosts" section of the usage page advises, saw
  every HTTP/2 request as hostless. Found while splitting the method for SonarQube (Vidocq/vidocq#285).
- **Minimal reproduction**: a TLS server whose handler answers
  `req.headers().firstOrNull("host") + "|" + req.uri().getAuthority()`, called with an `HttpClient` on
  `HTTP_2`: the body is `null|null` instead of `127.0.0.1:<port>|127.0.0.1:<port>`.
- **Cause**: `extractPseudoHeaders` appended the `host` header at the end of the list, then compacted the
  list without its pseudo-headers over the count read before the append, and set the new count: the
  appended field fell past the end of the list.
- **Fix**: the `host` header is appended once the list is compacted, unless the request carries one.

---

## CHAPPE-046 — HPACK accepted Huffman padding that is not a prefix of EOS

- **Date**: 2026-10-23
- **Status**: FIXED on `refactor/zero-issues-2` (`HpackHuffmanPaddingTest`)
- **Module**: `chappe-http` (`h2/HpackHuffman.decode`)
- **Symptom**: a Huffman string whose padding holds a 0 bit followed by 1 bits (`101`, `011`) decoded
  without error, where RFC 7541 §5.2 makes any padding other than the most significant bits of the EOS code
  (all 1s) a decoding error, hence a `COMPRESSION_ERROR`. Found while splitting the method for SonarQube
  (Vidocq/vidocq#285).
- **Minimal reproduction**: `HpackHuffman.decode(ByteBuffer.wrap(new byte[] {0x05}), 1)` returns `"0"`
  (the 5-bit code of `'0'`, then padding `101`) instead of throwing.
- **Cause**: the padding counter was reset to 0 by a 0 bit inside a code, then counted the 1 bits after it,
  so only the trailing run of 1s was checked, not every bit read since the last symbol.
- **Fix**: a 0 bit inside a code makes the padding invalid until the next symbol.

---

## CHAPPE-049 — `Filter.accessLog` wrapped a handler's checked exception in a `RuntimeException`

- **Date**: 2026-10-23
- **Status**: FIXED on `refactor/zero-issues-3` (`AccessLogFilterTest`)
- **Module**: `chappe-api` (`Filter.accessLog(Consumer)`)
- **Symptom**: a handler behind `Filter.accessLog` that throws a checked exception (an `IOException`, say)
  made the filter throw `new RuntimeException(e)` instead. A filter placed around the access log that catches
  the original type (to map a backend failure to `503`, for instance) never saw it; unchecked exceptions and
  errors went through unchanged, so only checked ones were affected. Found while fixing SonarQube's `java:S112`
  and `java:S1181` on that method (Vidocq/vidocq#285).
- **Minimal repro**:
  ```java
  Handler h = Filter.accessLog(lines::add).apply(_ -> { throw new IOException("down"); });
  h.handle(request); // threw RuntimeException(IOException), expected the IOException itself
  ```
- **Cause**: the filter caught `RuntimeException | Error` and `Exception` separately to log the `500` line, and
  rethrew the latter wrapped, although `Handler.handle` declares `throws Exception` and could rethrow it as is.
- **Fix**: the `500` line is written in a `finally` block when the handler did not answer, and the exception
  goes on as it was thrown, checked or not. The log line itself is unchanged.

---

## CHAPPE-042 — the bench images no longer build: vidocq-parent SNAPSHOT is not resolvable

- **Date**: 2026-10-23
- **Status**: FIXED on `feat/bench-pilot` (`chappe-shootout-jvm:local` built on macuntu)
- **Module**: `chappe-bench` (`docker/Dockerfile`, `docker/shootout/Dockerfile.jvm`,
  `docker/shootout/Dockerfile.chappe-native`)
- **Symptom**: `run-remote.sh shootout` (and `jmh`, `compare`) fails while building the images:
  `Non-resolvable parent POM: io.vidocq:vidocq-parent:pom:0.4.0-SNAPSHOT (absent) (remote repositories: central)`.
- **Minimal repro**:
  ```
  COMPOSE_PROFILES=servers docker --context macuntutailscale compose \
    -f chappe-bench/docker/shootout/docker-compose.yml build chappe-jvm
  ```
- **Cause**: Chappe's parent became `io.vidocq:vidocq-parent`, a SNAPSHOT published on Central's snapshot
  repository. CI declares that repository in the settings written by `Vidocq/ci` `setup-maven`; the image
  builds ran a bare `mvn` from `maven:4.0.0-rc-5`, which only knows Maven Central. They also still used the
  Maven 4 release candidate the workspace left for 3.9.x.
- **Fix**: `chappe-bench/docker/maven-settings.xml` declares the snapshot repository (the same as
  `setup-maven`), and the three Dockerfiles build on `eclipse-temurin` with the repository's `./mvnw -s` that
  file, so the image builds use the Maven version pinned in `.mvn/wrapper`, as CI does.

---

## CHAPPE-041 — the shootout's default CPU sets put the client on the servers' physical cores

- **Date**: 2026-10-23
- **Status**: FIXED on `feat/bench-pilot` (`a082b45`); verified on macuntu on 2026-10-22: the harness derived servers
  `0,6,1,7,2,8,3,9` / client `4,10,5,11` and recorded them in `fingerprint.json`
- **Module**: `chappe-bench` (`docker/shootout/docker-compose.yml`, `docker/shootout/client/run-shootout.sh`)
- **Symptom**: in bridge mode the shootout pins the servers to `SERVER_CPUSET=0-3` and the `wrk2` client to
  `CLIENT_CPUSET=4-7`. On macuntu (Intel Core i7-8700B, 6 cores / 12 threads) logical CPUs 6 and 7 are the
  hyper-thread siblings of CPUs 0 and 1, so the client and the server under test share two physical cores. The
  load generator steals cycles from the server it measures, and the two sets are not the "disjoint" split the
  README describes.
- **Minimal repro**:
  ```
  docker --context macuntutailscale run --rm alpine sh -c \
    'for c in /sys/devices/system/cpu/cpu[0-9]*; do echo "$c $(cat $c/topology/thread_siblings_list)"; done'
  # cpu0 0,6  cpu1 1,7  cpu2 2,8  cpu3 3,9  cpu4 4,10  cpu5 5,11  (cpu6..11 mirror them)
  ```
- **Cause**: the defaults assume that CPUs 0-7 are eight distinct physical cores. Linux numbers the first thread
  of every core before any sibling, so on a 6-core SMT host CPUs 6 and 7 are second threads of cores 0 and 1.
- **Impact**: bridge-mode figures (e.g. the 2026-05-17 section of `BENCHMARKS.md`) were measured with client/server
  contention. The canonical 2026-05-18 run is in unleashed mode, which pins nothing; this bug does not change it.
- **Fix**: derive the default sets from the host topology: whole physical cores with their siblings, about a third
  of them for the client, the rest for the servers, never shared. `SERVER_CPUSET` / `CLIENT_CPUSET` still override.

---

## CHAPPE-040 — gRPC-Web content types and trailer names broke under a Turkish default locale

- **Date**: 2026-10-22
- **Status**: FIXED on `fix/error-prone-shipped-code` (`GrpcWebLocaleTest`, `GrpcWebFramingTest`,
  `IndexMojoTest.anUppercaseExtensionIsRecognizedUnderATurkishDefaultLocale`)
- **Module**: `chappe-api` (`DefaultRouterBuilder.grpcWeb`, `GrpcWebBufferedCall`, `client.GrpcWebClient`),
  `chappe-http` (`grpc.GrpcWebFraming`), `chappe-static-index-maven-plugin` (`IndexMojo`)
- **Symptom**: on a JVM whose default locale is Turkish (or Azerbaijani), `"ID".toLowerCase()` gives
  `"ıd"` with a dotless `ı`. A gRPC-Web request with `Content-Type: APPLICATION/GRPC-WEB` got `415`; a
  trailer added as `X-Trace-ID` left as `x-trace-?d` (the dotless `ı` is not ASCII) over HTTP/1.1 and as
  `x-trace-ıd` over HTTP/2; `GrpcWebClient` filed an `X-Trace-ID` trailer under `x-trace-ıd`, so
  `trailers().get("x-trace-id")` was `null`. The static-index plugin read `LOGO.GIF` as `gıf`: indexed as
  `application/octet-stream` and gzipped although it is an image. Found by Error Prone's
  `StringCaseLocaleUsage` in the SonarQube import (Vidocq/vidocq#285).
- **Minimal reproduction**: `Locale.setDefault(Locale.forLanguageTag("tr"))`, then
  `GrpcWebFraming.parseTrailerPayload("X-Trace-ID:1\r\n".getBytes(US_ASCII))` returns `{x-trace-ıd=1}`.
- **Cause**: `String.toLowerCase()` without an argument follows the default locale; protocol tokens
  (media types, header names, file extensions) must be lowercased with `Locale.ROOT`, as the rest of Chappe
  already does (`AcceptEncoding`, `Filter`, `HttpMethod`).
- **Fix**: `toLowerCase(Locale.ROOT)` at the seven call sites. No call without a locale is left in the
  shipped modules (`chappe-bench` keeps three: it is not shipped).

---

## CHAPPE-039 — A header or codec set while `send` wrote the initial headers was silently lost

- **Date**: 2026-10-22
- **Status**: FIXED on `fix/grpc-initial-headers-race`
- **Module**: `chappe-http` (`GrpcCallImpl`, `GrpcWebCallImpl`)
- **Symptom**: a thread calling `addHeader` or `useResponseEncoding` while another thread's `send` wrote the
  initial headers got no error, and its change was lost: the header never left, and a codec chosen at that
  moment compressed the message although the initial headers announced none (no `grpc-encoding`), which the
  client cannot decode. Found by Infer's RacerD in the first run of the analysis plan (Vidocq/vidocq#269):
  `initialHeadersSent` was read without the lock that `send` and `complete` hold.
- **Minimal reproduction**: `chappe-http/.../grpc/GrpcCallInitialHeadersTest`: the connection writes through a
  channel the test holds, so `send` stops inside the write of the initial headers it has already built; then
  `addHeader("x-late", "1")` or `useResponseEncoding("gzip")` on another thread returned normally, for gRPC
  and gRPC-Web alike (4 tests).
- **Cause**: `send` builds the initial headers, writes them, then sets `initialHeadersSent`, all under
  `writeLock`; `addHeader` and `useResponseEncoding` checked the flag and changed the response state without
  it, so a change landing between the build and the flag was neither sent nor refused. `addTrailer` had the
  same shape against `complete`, in a window too narrow for a test to hold open.
- **Fix**: every access to the response state (both builders, the flag, the codec) under `writeLock`. A change
  made during the write waits for it, then gets `IllegalStateException`, as any change after the headers
  left. Infer reports no race left in Chappe (4 before).

---

## CHAPPE-038 — The build identity shows `${git.commit.id.abbrev}` when git-commit-id does not run

- **Date**: 2026-10-21
- **Status**: FIXED on `feat/discreet-server-header` (2026-10-22)
- **Module**: `chappe-api` (`BuildInfo`, `chappe-build.properties`), shown by `chappe-http` (`HttpResponseWriter`)
- **Symptom**: the `Server` and `X-Chappe-Build` headers of every response, and the startup line of
  `chappe serve`, read `Chappe/0.4.0-SNAPSHOT+${git.commit.id.abbrev} (2026-10-21T21:33:00Z)` when the build
  did not run git-commit-id-maven-plugin: a build from a source archive without `.git`, or with
  `-Dmaven.gitcommitid.skip=true`. Found by the first ZAP scan of `chappe serve` (Vidocq/vidocq#273), whose
  version-disclosure rule quoted the header.
- **Minimal reproduction**: `./mvnw -pl chappe-cli -am package -DskipTests -Dmaven.gitcommitid.skip=true`,
  then `java --enable-preview -jar chappe-cli/target/chappe-cli-*-shaded.jar serve --root .` and
  `curl -sI http://127.0.0.1:8080/`: `Server: Chappe/0.4.0-SNAPSHOT+${git.commit.id.abbrev} (…)`.
- **Cause**: `chappe-build.properties` filters `${git.commit.id.abbrev}`, which only the plugin defines;
  `chappe-api/pom.xml` gives a default to `git.commit.id` (`unknown`), not to `git.commit.id.abbrev`. Maven
  leaves the placeholder as is, so `BuildInfo` finds the property, with that text, and its own `unknown`
  fallback never applies.
- **Fix**: a default `git.commit.id.abbrev` (`unknown`) in `chappe-api/pom.xml`, and `BuildInfo` reading a
  missing, blank or still `${…}` value as `unknown` (`BuildInfoTest`). The headers no longer carry the build
  by default either: `Server: Chappe` unless the server exposes it (`exposeBuildInfo`).

---

## CHAPPE-037 — The buffer pool never served a second connection

- **Date**: 2026-10-21
- **Status**: FIXED on `fix/buffer-pool-virtual-threads`
- **Module**: `chappe-http` (`ByteBufferPool`), used by `chappe-core` (`ChappeServer.handleConnection`)
- **Symptom**: every connection allocated two new direct buffers (2 × 16 KiB) instead of reusing those of
  closed connections; `clear()` at server stop emptied nothing. Found from SonarQube `java:S5164`
  ("call remove() on this ThreadLocal") in the first analysis (Vidocq/vidocq#284).
- **Minimal reproduction**: `chappe-http/.../ByteBufferPoolTest`: 100 connections one after the other, each
  on its own virtual thread, acquire then release a buffer. Before the fix: 100 distinct buffers; a buffer
  released on one virtual thread was never handed to the next.
- **Cause**: the pool lived in a `ThreadLocal`, on the assumption that virtual threads share their carrier's
  thread-locals. They do not: each virtual thread has its own (JEP 444), so each connection's pool was empty
  when it opened and was dropped with its thread.
- **Fix**: one pool shared by every connection, a lock-free last-in first-out deque bounded by its maximum
  (1024 buffers in `ChappeServer`), accepting direct buffers of its own capacity only. Measured in
  `BENCHMARKS.md` (2026-10-21): no change of connection throughput on macOS, where opening a loopback
  connection costs about 650 µs whatever the server; the saving is the direct memory.

---

## CHAPPE-036 — The TLS handshake read the socket before unwrapping buffered records

- **Date**: 2026-10-18
- **Status**: FIXED on `fix/24-handshake-unwrap-first` (chappe#24)
- **Module**: `chappe-http` (`SslHandler.runHandshake`)
- **Symptom**: a TLS 1.2 client with a certificate, on a listener asking for one, never completed its
  handshake: the server waited on the socket while the client waited for the server's `Finished`, until
  the handshake deadline (`idleTimeout`). Latent since chappe#29 added client certificates.
- **Minimal reproduction**: `chappe-tests/.../TlsBufferedClientFlightTest` (TLSv1.2): a hand-driven
  `SSLEngine` client sends its last flight in one write. Before the fix: no `Finished` within 5 s. A probe
  in `runHandshake` showed the server unwrap 1043 of 1094 bytes, stop on `NEED_TASK` with 51 bytes left
  (`ChangeCipherSpec` and `Finished`), then block on `channel.read`.
- **Cause**: the `NEED_UNWRAP` case read the socket first, and its unwrap loop stops when the engine asks
  for a task or a wrap, so whole records could stay buffered: the read-before-unwrap shape of CHAPPE-004 bug
  C, left in the handshake. The JDK's TLS 1.3 client sends its last flight as one record, so TLS 1.3 did not
  show it.
- **Fix**: the handshake unwraps what is buffered first and reads the socket only when nothing is buffered or
  the last unwrap returned `BUFFER_UNDERFLOW`, as `readInternal` does.

---

## CHAPPE-035 — Request exposes no connection identity nor the HTTP/2 stream id

- **Date**: 2026-10-14
- **Status**: FIXED (commit `79b485e`, branch `pr/ybl/chappe-connection-ids`)
- **Module**: `chappe-api` (`Request`, `ForwardingRequest`), `chappe-http` (`ConnectionInfo`,
  `HttpRequestImpl`, `h2/Http2Connection`)
- **Symptom**: a handler could not tell which connection carried a request, nor which HTTP/2
  stream; needed by foy BUG-20261009-09.
- **Minimal reproduction**: `chappe-tests/.../ConnectionInfoTest`
  (`keepAliveRequestsShareTheConnectionId`, `http2StreamsShareTheConnectionIdAndCarryTheirStreamId`):
  `Request` had no way to read either value.
- **Cause**: `ConnectionInfo` carried addresses and TLS only, and the stream id stayed in
  `Http2Stream`.
- **Fix**: `ConnectionInfo` gains an `id` assigned from a JVM-wide counter;
  `Request.connectionId()` (`OptionalLong`) and `Request.streamId()` (`OptionalInt`, empty over
  HTTP/1.1) are forwarded by `ForwardingRequest`.

---

## CHAPPE-034 — concurrent HTTP/2 responses could reach the wire out of HPACK order

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(http): encode and write each HTTP/2 header block atomically
  (CHAPPE-034)`, branch `pr/ybl/chappe-h2-header-list`)
- **Module**: `chappe-http` (`h2/Http2FrameWriter`, `h2/Http2Connection`, `grpc/GrpcCallImpl`,
  `grpc/GrpcWebCallImpl`)
- **Symptom**: when several streams of one connection answered at the same time, the client
  decoded a response with another stream's header values, values under the wrong name, missing
  fields, or failed with an invalid HPACK index (`COMPRESSION_ERROR`). From then on the
  connection's HPACK context stayed broken. The response headers, the trailers and the gRPC /
  gRPC-Web headers and trailers were all affected.
- **Minimal reproduction**: `chappe-tests/.../Http2ConcurrentHeaderEncodingTest`
  (`concurrentResponsesDecodeInTheOrderTheyWereEncoded`): 64 streams per round, 30 rounds, on one
  h2c connection; every handler waits on a latch so all 64 answer at once, with an `x-echo` value
  that repeats across rounds, an `x-nonce` new in each round, and for one stream in three a
  trailer. The client decodes every block in order with chappe's own `HpackDecoder`. Before the
  fix it failed in round 0 on 5 runs out of 5 (wrong `x-echo`, missing `x-nonce`, or
  `Invalid HPACK index: 122`).
- **Cause**: `HpackEncoder` inserts into its dynamic table as it encodes (literals with
  incremental indexing), so the peer must decode the blocks in the order they were encoded
  (RFC 7541 §2.2). `Http2Connection.sendResponse` and the gRPC calls encoded a block with
  `hpackEncoder().encode(...)` and wrote it with a separate `frameWriter.writeHeaders(...)`. The
  encoder's lock and the writer's lock were taken one after the other, never together: stream A
  encodes, stream B encodes, B takes the write lock first, and the peer applies B's insertions
  before A's.
- **Fix**:
  - `Http2FrameWriter.writeHeaderBlock(streamId, encoder, endStream)` runs the encoding callback
    and writes HEADERS and its CONTINUATION frames under the write lock, in one step. The
    pre-encoded `writeHeaders(byte[])` is removed, so no block can be written apart from its
    encoding.
  - `sendResponse` goes through it for its headers and trailers. `GrpcCallImpl` (initial headers,
    trailers-only response, trailers) and `GrpcWebCallImpl` use the new
    `Http2Connection.writeResponseHeaders` and `writeTrailers`, which do the same. The public
    `hpackEncoder()` accessor is removed.
  - In `sendResponse`, the RFC 9113 §5.4.2 check (no block for a stream the peer reset) runs inside
    the callback, under the same lock, right before encoding; it now covers the trailers too. The
    gRPC paths keep sending on a cancelled stream, as before: their deadline cancels the stream
    itself, then sends `DEADLINE_EXCEEDED` (`Http2GrpcTransportTest.deadlineExceededViaGrpcTimeout`).
  - A write that fails once the block is encoded (any `Throwable`, an `Error` included) closes the
    transport: the peer's HPACK state is undefined from then on. An encoding failure (an invalid field) sends nothing and leaves the
    table untouched, as before.
  - The lock spans one header block only: no body write or flow-control wait runs under it.
  - Mutation check: encoding before taking the write lock makes the test fail again (3 runs out of
    3).

## CHAPPE-033 — the HPACK decoder followed the peer's table size and trusted declared lengths

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(http): bound the HPACK decoder by our own settings and check every
  declared length (CHAPPE-033)`, branch `pr/ybl/chappe-h2-header-list`)
- **Module**: `chappe-http` (`h2/HpackDecoder`, `h2/HpackHuffman`, `h2/HpackEncoder`,
  `h2/Http2Connection`)
- **Symptom**:
  - **Table size (interop and memory).** A client that sent `SETTINGS_HEADER_TABLE_SIZE = 0` (its
    own decoder keeps no dynamic table), or a value of 2^31 or more, had its connection ended with
    `GOAWAY(COMPRESSION_ERROR)` on its first indexed reference to an entry it had inserted. A huge
    value, or a dynamic table size update of any size, let the decoder's table grow the heap per
    connection without bound. A size update in the middle of a block was applied silently.
  - **Untrusted lengths.** A block of 8 bytes declaring a 2 GiB string made the decoder allocate
    it before checking the block: an `OutOfMemoryError` (or a `NegativeArraySizeException` for a
    Huffman string of 1 GiB). An overflowing or truncated integer, a truncated or invalid Huffman
    string, or index 0 threw a `RuntimeException`. None of these were `Http2ConnectionException`s:
    they escaped `Http2Connection.run()`, and the connection closed without a `GOAWAY`.
  - **Encoder.** Our encoder ignored the peer's `SETTINGS_HEADER_TABLE_SIZE` and kept inserting
    into a 4,096-octet table, so a client that advertised 0 could not decode our responses.
- **Minimal reproduction**:
  - `chappe-tests/.../Http2HpackHardeningTest`: `aClientAdvertisingAZeroHeaderTableIsServed`,
    `aClientAdvertisingAHeaderTableOf2Pow31IsServed`, `aClientAdvertisingTheMaximumHeaderTableIsServed`
    (`GOAWAY(COMPRESSION_ERROR)` instead of `200`);
    `aSizeUpdateAboveTheAdvertisedSizeEndsTheConnectionWithCompressionError` and
    `aSizeUpdateInTheMiddleOfABlockEndsTheConnectionWithCompressionError` (accepted, no `GOAWAY`);
    `aShortBlockDeclaringATwoGibStringEndsTheConnectionWithCompressionError` and
    `aTruncatedHuffmanStringEndsTheConnectionWithCompressionError` (the connection closed without
    a `GOAWAY`).
  - `chappe-http/.../HpackDecoderHardeningTest`:
    `aTenByteBlockDeclaringATwoGibStringIsACompressionErrorWithoutAllocating`
    (`OutOfMemoryError: Requested array size exceeds VM limit`, which killed the Surefire fork),
    `aHuffmanStringLongerThanTheBlockIsACompressionErrorWithoutAllocating`
    (`NegativeArraySizeException`), `aTruncatedHuffmanStringIsACompressionError` and
    `anIntegerCutBeforeItsLastOctetIsACompressionError` (`BufferUnderflowException`),
    `aHuffmanStringCutInsideASymbolIsACompressionError` (`IllegalArgumentException`),
    `indexZeroIsACompressionError` (`IndexOutOfBoundsException`),
    `anIntegerPastIntMaxValueIsACompressionError`,
    `anIntegerWithTooManyContinuationOctetsIsACompressionError`,
    `aSizeUpdateAboveTheAdvertisedMaximumIsACompressionError` and
    `aSizeUpdateInTheMiddleOfABlockIsACompressionError` (accepted).
- **Cause**:
  - `Http2Connection.handleSettings` resized the decoder's dynamic table to the peer's
    `SETTINGS_HEADER_TABLE_SIZE`, read as a signed `int`. That setting bounds the *sender's
    encoder* (RFC 9113 §6.5.2, RFC 7541 §4.2): our decoder's bound is the value we advertise
    (4,096), and the peer's encoder lowers it only with size updates (RFC 7541 §6.3). The decoder
    applied every size update, whatever its value and wherever it came in the block.
  - `HpackDecoder.decodeString` allocated `new byte[length]`, and `HpackHuffman.decode`
    `new byte[length * 2]`, before checking `length` against the block. `decodeInteger` had no
    bound on its continuation octets and overflowed silently. Huffman and index errors were
    `IllegalArgumentException`s and `IndexOutOfBoundsException`s, and `run()` caught only
    `IOException`.
- **Fix**:
  - The decoder's table is bounded by our advertised `SETTINGS_HEADER_TABLE_SIZE`. A size update
    above it, or after the first field of a block, is a `COMPRESSION_ERROR` (RFC 7541 §4.2, §6.3).
  - The peer's `SETTINGS_HEADER_TABLE_SIZE` now goes to the encoder, read as unsigned: its table
    is `min(4096, setting)`, and a change is signalled by a size update at the start of the next
    block, preceded by the smallest size reached in between (RFC 7541 §4.2). The encoder is now
    guarded by a `ReentrantLock`.
  - A string length past the rest of the block, an integer past `Integer.MAX_VALUE` or longer
    than 5 continuation octets, a truncated integer, an invalid Huffman string and index 0 are
    `COMPRESSION_ERROR`s (RFC 7541 §5.1, §5.2, §6.1), checked before any allocation. The Huffman
    output buffer is sized from the 5-bit shortest code. Every HPACK error is a connection error
    of type `COMPRESSION_ERROR` (RFC 9113 §4.3), so the connection ends with a `GOAWAY`.
  - As a safety net, a `RuntimeException` that reaches `Http2Connection.run()` now ends the
    connection with `GOAWAY(INTERNAL_ERROR)`.
- **Not covered**: the encoder's output order. The lock added here guards the encoder's table
  only; a block encoded under it could still be written after a block encoded later. That race
  is now reproduced and fixed as CHAPPE-034.

---

## CHAPPE-032 — an HTTP/2 header list past 8,192 bytes ended the whole connection

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(http): answer 431 per stream for an oversized HTTP/2 header list
  (CHAPPE-032)`, branch `pr/ybl/chappe-h2-header-list`)
- **Module**: `chappe-http` (`h2/Http2Connection`, `h2/Http2Settings`, `h2/HpackDecoder`)
- **Symptom**: chappe advertised a fixed `SETTINGS_MAX_HEADER_LIST_SIZE` of 8,192 bytes, whatever
  `maxHeaderSize`: raising `maxHeaderSize` did not help HTTP/2, and a header section HTTP/1.1
  accepted could fail over HTTP/2. A list past 8,192 bytes, or a block of more than 8,192 encoded
  bytes, ended the connection with `GOAWAY(ENHANCE_YOUR_CALM)`, cutting every other stream on it,
  where HTTP/1.1 answers `431` on the request alone.
- **Minimal reproduction**: `chappe-tests/.../Http2HeaderBlockLimitTest`
  (`aHeaderListOverTheLimitGets431OnItsStreamOnly`: a 12 KiB header got GOAWAY instead of `431`;
  `theAdvertisedLimitDerivesFromMaxHeaderSize`: the SETTINGS carried 8,192;
  `aRaisedMaxHeaderSizeLetsALargeHeaderListThrough`: a 20 KiB header with `maxHeaderSize(32768)` got
  GOAWAY).
- **Cause**: `Http2Connection` built its settings and its HPACK decoder from `Http2Settings.DEFAULT`
  and never read `config.maxHeaderSize()`. One limit served both purposes: the polite limit the
  server advertises and the abuse cap of CHAPPE-024. `HpackDecoder` threw at that limit in the middle
  of the block, so the dynamic table could not stay in sync for a stream that went on.
- **Fix**: three limits, computed once per connection with saturating arithmetic.
  - **S**, the advertised `SETTINGS_MAX_HEADER_LIST_SIZE` = `maxHeaderSize + 32 * 100` (11,392 by
    default): room for the 32-octet per-field overhead of RFC 9113 §6.5.2 on the 100 fields the
    HTTP/1.1 parser accepts. A list past S is still decoded whole, so the HPACK context stays in
    sync (RFC 7541 §2.3.2); the request never reaches the handler, and its stream gets `431 Request
    Header Fields Too Large`, then `RST_STREAM(NO_ERROR)` if its body has not ended, as an early
    response does (CHAPPE-023). Trailers past S get `RST_STREAM(ENHANCE_YOUR_CALM)`, since the
    response may be under way. A stream that is not served (refused or reset) is decoded under the
    hard cap only and never gets a `431`.
  - **H_enc**, the encoded block cap = `max(4 * S, 64 KiB)` (65,536 by default): a HEADERS block
    plus its CONTINUATION frames past it ends the connection with `GOAWAY(ENHANCE_YOUR_CALM)` before
    the fragment is buffered (the CHAPPE-024 flood defence; the heap per connection stays bounded by
    it).
  - **H_dec**, the decoded list cap = `max(8 * S, 256 KiB)` (262,144 by default): a list past it (an
    HPACK amplification: a one-byte reference can stand for a 4 KiB dynamic table entry) ends the
    connection with `GOAWAY(ENHANCE_YOUR_CALM)`.
- **Note**: `SETTINGS_MAX_HEADER_LIST_SIZE` is advisory (RFC 9113 §6.5.2): compliant clients do
  not send a larger list, so the `431` serves the clients that ignore the setting.

---

## CHAPPE-031 — a very large or negative idleTimeout killed the accept loop

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(core): saturate the idle SO_TIMEOUT so no idleTimeout kills the accept
  loop (CHAPPE-031)`, branch `pr/ybl/chappe-timeouts`)
- **Module**: `chappe-core` (`ChappeServer.acceptLoop`)
- **Symptom**: with `idleTimeout` above `Integer.MAX_VALUE` ms (about 24.8 days), with
  `ChronoUnit.FOREVER.getDuration()`, or with a negative value, the server started but never
  answered: connections were accepted by the kernel and then left unhandled, silently.
- **Minimal reproduction**: `chappe-tests/.../ServerLifecycleTest`
  (`aVeryLargeIdleTimeoutStillAccepts` with 30 days and `FOREVER`,
  `aNegativeIdleTimeoutDoesNotKillTheAcceptLoop` with -1 s): before the fix the client read hit its
  own 5 s `SO_TIMEOUT`.
- **Cause**: `acceptLoop` computed `(int) config.idleTimeout().toMillis()` once. Past 24.8 days the
  cast overflowed to a negative value, `FOREVER` made `toMillis()` throw `ArithmeticException`, and
  a negative `idleTimeout` stayed negative. `setSoTimeout` then threw `IllegalArgumentException`,
  and `acceptLoop` catches only `IOException`: the accept thread died. `ServerConfig` validates
  neither bound. Found by the final review of the connection-timeouts branch (pre-existing).
- **Fix**: `ChappeServer.soTimeoutMillis` saturates the value at `Integer.MAX_VALUE` ms and maps
  `null`, zero and negative to 0 (no bound). The `SO_TIMEOUT` is informative only on blocking
  `SocketChannel` reads; the real bounds (`BoundedReads`, `TimedReadChannel`, the handshake deadline)
  already saturate.
- **Follow-up (OPEN)**: a zero or negative `idleTimeout` still does not mean "no bound" for the idle
  waits: `BoundedReads.readWithTimeout` arms a watchdog that fires at once, so a connection waiting
  for a request may be closed immediately. Either treat it as no bound, as `readTimeout` does, or
  reject it in `ServerConfig`; a separate decision.

---

## CHAPPE-030 — an ephemeral port could be lost between the probe and the bind

- **Date**: 2026-10-12
- **Status**: FIXED for non-wildcard hosts (commit `fix(core): bind port 0 directly on a specific
  address (CHAPPE-030)`, branch `pr/ybl/chappe-timeouts`). For a wildcard host the probe-then-bind
  window stays open and is repaired by the retry.
- **Module**: `chappe-core` (`ChappeServer.bindWithRetry`, `resolveBindPort`)
- **Symptom**: with `port(0)`, `start()` could fail or sleep 100-400 ms and retry although the
  machine had plenty of free ports, when many servers started at once in the same JVM or when other
  processes were binding ephemeral ports.
- **Minimal reproduction**: none deterministic; the race cannot be forced.
  `ServerLifecycleTest.manyPortZeroServersStartConcurrentlyWithoutError` (8 threads x 25 servers on
  `127.0.0.1:0`) is a stress test that passed before the fix too, so it was not RED. The property
  test `portZeroReportsTheBoundPortAndKeepsTheConfig` pins the contract.
- **Cause**: `resolveBindPort()` bound a throwaway socket to `127.0.0.1:0`, read its port and closed
  it, then the real listener bound that port. Anyone could take the port between the close and the
  bind; only the 5-attempt retry repaired it.
- **Fix**: when `config.port() == 0` and the host is not a wildcard address
  (`InetAddress.isAnyLocalAddress()`, resolved once outside the retry loop), the listener binds
  `host:0` directly, so the kernel chooses and binds atomically. `port()` and `localAddress()` already
  read the bound port back; `ServerConfig.port` stays 0.
- **Wildcard hosts are deliberately unchanged**: binding port 0 directly on `0.0.0.0` would
  re-introduce CHAPPE-004 #3 (a port free on the wildcard but held by a foreign process on
  `127.0.0.1`/`::1`). The loopback probe stays there, with its window repaired by the retry. Closing
  that window would need an OS-dependent approach that has not been spiked on macOS and Linux.
- **See also**: CHAPPE-004.

---

## CHAPPE-029 — a peer that stopped reading blocked HTTP/2 writes forever

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(http): apply writeTimeout to HTTP/2 writes (CHAPPE-029)`,
  branch `pr/ybl/chappe-timeouts`)
- **Module**: `chappe-http` (`Http2FrameWriter`, `Http2Connection`)
- **Symptom**: `writeTimeout` bounded HTTP/1.1 writes only. On HTTP/2, a peer that opened its
  flow-control windows, sent a request and then stopped reading its socket made the server's
  `channel.write` block forever. That write runs under the frame writer's single lock, so every
  other writer of the connection queued behind it: the connection thread (SETTINGS and PING acks),
  every other stream's response, the WINDOW_UPDATEs a request body read sends (CHAPPE-024 (a)),
  RST_STREAM and GOAWAY. The connection and its threads stayed open for as long as the peer liked.
- **Minimal reproduction**: `chappe-tests/.../Http2WriteTimeoutTest`
  (`aPeerThatStopsReadingIsCut`, `aPeerThatStopsReadingIsCutOverTls`): a client with a 2 KiB
  receive buffer opens both windows to 2^31 − 1, asks for a 32 MiB body and reads nothing for 3 s.
  Before the fix it then received the whole 32 MiB and no EOF within 10 s.
- **Cause**: `Http2FrameWriter.flushBuffer()` looped on `channel.write(writeBuffer)` with no bound,
  and `Http2Connection` never passed `config.writeTimeout()` to the writer.
- **Fix**: `Http2FrameWriter` takes a `writeTimeout` and a `Closeable`, and each write of a flush
  goes through `BoundedWrites.writeWithTimeout`, as HTTP/1.1 does. A flush is at most the 16 KiB
  frame buffer, and a partial write is progress, so over h2c only a socket that accepts nothing for
  `writeTimeout` is cut. Over TLS one bounded call is one `SslHandler.write` of the whole flush
  (up to 16 KiB), so a slow but progressing TLS peer is cut when that whole flush takes longer than
  `writeTimeout`, and the connection closes at most `writeTimeout` + 100 ms (`CLOSE_LOCK_WAIT_MS`,
  the wait of `SslHandler.close()` for the stalled writer's lock) after the write started.
  `Http2Connection` passes `config.writeTimeout()` and its write channel, which is the transport: the `SocketChannel` for h2c, the `SslHandler` for TLS. At the deadline
  the transport is closed: the stalled write fails, every other writer fails fast, the frame loop's
  read fails, and the existing `close()` cancels all the streams. On HTTP/2 a stalled flush
  therefore ends the whole multiplexed connection, every stream with it. The constructors without
  a `writeTimeout` keep no bound.
- **Found while testing**: on macOS loopback, a reader that drains 64 KiB every 100 ms still left
  single writes of a few hundred bytes blocked for about 420 ms (measured), the kernel waiting to
  reopen a closed receive window. A `writeTimeout` near half a second can therefore cut a healthy
  but pausing reader; the default (30 s) is far from it. `aSlowButProgressingReaderIsNotCut` runs
  with a 2 s bound for that reason.
- **Zero or negative bound (fix round 1)**: `BoundedWrites.writeWithTimeout` armed its watchdog
  with whatever it was given, so a zero or negative `writeTimeout` raced a close against the
  first write (a `null` one threw an NPE in the watchdog thread and left the write unbounded). On HTTP/1.1 that cut a response
  after its first bytes (pre-existing); with this fix it would have closed whole HTTP/2
  connections. `writeWithTimeout` now treats `null`, zero and negative as no bound and writes
  plain, on HTTP/1.1 and HTTP/2, the convention `readTimeout` and the TLS handshake bound already
  follow. Reproduction: `WriteTimeoutTest#zeroWriteTimeoutIsNoBound` and
  `Http2WriteTimeoutTest#aZeroWriteTimeoutIsNoBound` (the body was cut after 16 to 24 KiB).
- **The TLS close stays bounded (final review I1)**: that change also made the TLS close_notify
  (`SslHandler.close`, `closeNotifyAndDrain`) and the alert of a rejected handshake
  (`sendPendingAlert`) unbounded under a zero or negative `writeTimeout`: a peer that stopped
  reading, with the send buffer full, pinned the closing thread until `stop()`. The `SslHandler`
  constructor now turns a `null`, zero or negative value into `CLOSE_WRITE_FALLBACK`, the 2 s
  lingering budget (`LingeringClose.TIME`), and every close write uses that one field
  (`HttpConnection` no longer passes `config.writeTimeout()` to `closeNotifyAndDrain`). A `null`
  value used to fall back to the 30 s default instead. Reproduction:
  `TlsCloseBoundTest#aPeerThatStopsReadingCannotPinTheClose` (zero, negative and `null`; a raw
  32 MiB write holds the stalled socket): before, `close()` was still blocked after 5 s; after, it
  ends at the 2 s budget.
- **Follow-ups (OPEN)**:
  - `Http2Connection.waitForSendWindow` waits on its condition with no bound: a peer that never
    sends WINDOW_UPDATE parks the response thread forever. That is a flow-control stall, not a
    socket-write stall, so `writeTimeout` does not cover it. Fix: bound the wait and reset the
    stream, as a separate decision.
  - Each bounded write starts one watchdog virtual thread (CHAPPE-022 (a)). Every frame write ends
    in a flush, and a full 16 KiB DATA frame plus its 9-byte header spans two flushes of the 16 KiB
    buffer, so a 32 MiB body costs about 4,096 watchdogs (and as many write calls); a buffer of
    `maxFrameSize + 9` bytes would halve both. A `TimedWriteChannel`,
    a per-connection write deadline followed by one watchdog like `TimedReadChannel`, would remove
    that cost for HTTP/1.1 and HTTP/2 alike.

---

## CHAPPE-028 — a TLS client that never completed its handshake held its virtual thread forever

- **Date**: 2026-10-12
- **Status**: FIXED (commit `fix(tls): bound the TLS handshake by the idle timeout (CHAPPE-028)`,
  branch `pr/ybl/chappe-timeouts`)
- **Module**: `chappe-http` (`SslHandler`), `chappe-core` (`ChappeServer`)
- **Symptom**: on a TLS listener, a client that connected and sent nothing, sent only part of its
  ClientHello, or sent it one byte at a time, was never disconnected: its connection and virtual
  thread stayed open for as long as the client liked (a slowloris at the TLS layer). `readTimeout`
  and `idleTimeout` did not apply to the handshake.
- **Minimal reproduction**: `chappe-tests/.../TlsHandshakeTimeoutTest`
  (`aClientThatNeverSendsAClientHelloIsClosed`, `aPartialClientHelloIsClosed`,
  `aDripFeedingClientIsStillCutAtTheDeadline`): before the fix the client read hit its own 5 s
  `SO_TIMEOUT` instead of the server's close.
- **Cause**: `SslHandler.runHandshake()` blocks in `channel.read(netInBuffer)` on `NEED_UNWRAP`
  (and in `channel.write` on `NEED_WRAP`) with no bound. A partial ClientHello leaves the engine in
  `BUFFER_UNDERFLOW` and the loop reads again. Same class as CHAPPE-005 (the idle timeout that was
  a silent no-op).
- **Fix**: `SslHandler.doHandshake(Duration)` arms one total deadline for the whole handshake, and
  `ChappeServer.handleTlsConnection` passes `idleTimeout`. A watchdog virtual thread (same pattern
  as `TimedReadChannel`) closes the socket at the deadline, which wakes the blocked read or write;
  the handshake then fails with `SocketTimeoutException("TLS handshake timed out after N ms")`. The
  end of the handshake and the watchdog race on one compare-and-set, so exactly one wins. A total
  deadline, not a per-read one, so a drip-feeding client is cut too. The deadline is disarmed
  before the rejected-handshake path of CHAPPE-027 runs, so the alert and the lingering close keep
  their own budgets. `doHandshake()` without argument keeps no bound. That ordering is guarded by
  `TlsHandshakeTimeoutTest#aRejectedHandshakeKeepsItsAlertAndItsLingerPastTheDeadline` (a `NEED`
  listener with a 300 ms deadline: the client gets the alert record, and the server's full close
  comes after the 2 s linger); moving `disarm()` after the catch blocks makes it fail (full close at
  about 375 ms).
- **Follow-ups (OPEN)**:
  - the HTTP/1.1-over-TLS pre-read right after the handshake (`ChappeServer`, around
    `sslHandler.read(readBuffer)`) has no bound: a client that completes the handshake and then
    sends nothing holds its thread;
  - the HTTP/2 connection preface read over TLS (`Http2Connection.validateClientPreface`) has no
    bound either;
  - a dedicated `handshakeTimeout` setting (shorter default than `idleTimeout`, separate from the
    keep-alive idle bound) is not provided.

---

## CHAPPE-027 — a TLS handshake the server rejected ended with a bare close, without its alert

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(tls): refuse TLS 1.2 renegotiation and send the handshake alert (CHAPPE-027)`,
  branch `pr/ybl/chappe-tls-client-auth`)
- **Module**: `chappe-http` (`SslHandler`)
- **Symptom**: when JSSE rejected a handshake (a client without a trusted certificate under
  `ClientAuth.NEED`, no common protocol or cipher suite), the client saw the connection close
  ("Broken pipe", "Connection reset", "Remote host terminated the handshake", or EOF on its first
  read under TLS 1.3) instead of the alert that says why (`bad_certificate`, `certificate_required`,
  `handshake_failure`).
- **Minimal reproduction**: `chappe-tests/.../TlsHandshakeHardeningTest#tls12NeedRejectionSendsTheAlert`
  and `#tls13NeedRejectionSendsTheAlert`.
- **Cause**: `SslHandler.doHandshake()` rethrew the engine's `SSLException` without calling
  `wrap()`, which the `SSLEngine` contract requires to emit the alert the engine queued.
- **Fix**: on an `SSLException`, `doHandshake()` wraps and writes the pending alert (each write
  bounded by the write timeout), then half-closes and drains the socket within the lingering-close
  budget (`LingeringClose`, 2 s / 1 MiB), so a TCP reset caused by unread client bytes cannot destroy
  the alert, and rethrows; the server closes the socket as before. In the same commit, `SslHandler`
  refuses TLS 1.2 client-initiated renegotiation, so the `TlsInfo` read at the handshake cannot go
  stale.
- **Follow-up (FIXED in CHAPPE-028)**: the TLS handshake itself had no timeout.
  `SslHandler.doHandshake()` read without a bound, so a client that connected and never completed
  the handshake held its virtual thread (same class as CHAPPE-005). The handshake is now bounded
  by `idleTimeout` as a total deadline.

---

## CHAPPE-026 — over TLS and HTTP/2, a request reported cleartext and no client address

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): report TLS and HTTP/2 connection info to handlers (CHAPPE-026)`,
  branch `pr/ybl/chappe-tls-client-auth`)
- **Module**: `chappe-http` (`HttpConnection`, `h2/Http2Connection`), `chappe-core` (`ChappeServer`)
- **Symptom**: over TLS (HTTP/1.1 and HTTP/2 negotiated by ALPN), `Request.isSecure()` was `false`,
  `scheme()` was `"http"` and `remoteAddress()`/`localAddress()` were `null`. Over h2c the
  addresses were `null` too. Foy refused every TLS request on a CONFIDENTIAL constraint (it reads
  `isSecure()`), and Cassini's `SecurityContext.isSecure()` and `UriInfo` scheme were wrong.
- **Minimal reproduction**: `chappe-tests/.../ConnectionInfoTest` (h1 and h2 over TLS, keep-alive,
  `Router.mount`, h2c prior knowledge). Before the fix every case but cleartext HTTP/1.1 failed.
- **Cause**: `HttpConnection` filled the connection fields only when its `Closeable` was a
  `SocketChannel`; over TLS it is the `SslHandler`. `Http2Stream` creates one request per stream and
  nothing in `h2/` set connection fields.
- **Fix**: `ChappeServer` builds a `ConnectionInfo` (addresses and the `TlsInfo` that `SslHandler`
  reads at the end of the handshake) once per connection and passes it to `HttpConnection` and
  `Http2Connection`, which copies it into every stream's request. `Request.tls()` exposes the
  session.

---

## CHAPPE-025 — HTTP/2 request bodies are not capped by maxRequestSize

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): cap HTTP/2 request bodies at maxRequestSize (CHAPPE-025)`,
  branch `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`h2/Http2Connection`, `h2/Http2Stream`, `h2/Http2BodyInputStream`),
  `chappe-api` (`RequestBodyTooLargeException` Javadoc)
- **Symptom**: nothing in `h2/` read `maxRequestSize`: an HTTP/2 request body of any size was handed
  to the handler.
- **Minimal reproduction**: `chappe-tests/.../Http2RequestBodyLimitTest#aBodyOverTheLimitIsAnswered413WhenTheResponseHasNotStarted`
  (`maxRequestSize(1000)`, 1,200 bytes: the handler kept waiting for more).
- **Cause**: the limit was only wired in the HTTP/1.1 `setupBody()`.
- **Fix**: each stream counts the payload of its DATA frames against `maxRequestSize` (padding
  excluded: it is not body, and flow control already bounds it). A per-stream phase, changed by
  compare-and-set, decides what passing the limit does:
  - before the response starts, the body stays buffered (bounded by the stream window) until the
    reader, the response or the route decides: the handler's read fails with
    `RequestBodyTooLargeException` (the frame that passed the limit is never handed out), the
    buffered DATA is dropped and no longer credited, and the dispatch answers `413` instead of the
    handler's response, then, if the client is still sending, resets the rest of the upload with
    `RST_STREAM(NO_ERROR)` (CHAPPE-023);
  - once the response has started, the stream is reset with `RST_STREAM(CANCEL)` through
    `resetStream`, so its id joins the remembered resets and the DATA in flight is ignored;
  - a call the router sends to a gRPC handler (`GrpcDispatch` in `dispatchStream`, the hook of the
    readTimeout exemption), or to a gRPC-Web handler in binary mode (`GrpcWebDispatch` with
    `Mode.BINARY`), is exempt, even when its messages passed the limit before the route was known
    (`#aCallRoutedToAGrpcHandlerIsNotCappedByMaxRequestSize`,
    `#aCallRoutedToAGrpcWebBinaryHandlerIsNotCappedByMaxRequestSize`). Nothing bounds the total such a
    call receives: each message is bounded only when the handler reads it, at the 4 MiB receive
    message size of the gRPC layer. A client `content-type` exempts nothing
    (`#aGrpcContentTypeDoesNotExemptAPlainHandlerFromTheLimit`);
  - a gRPC-Web call in text mode (`application/grpc-web-text`) is not exempt from the cap nor from
    `readTimeout`: `GrpcWebCallImpl` reads its whole base64 body with `readAllBytes` before decoding
    it, so an exemption made it an unbounded heap buffer with no read timeout. A body over the cap
    ends the call with `RESOURCE_EXHAUSTED` before the handler runs
    (`#aGrpcWebTextBodyOverTheLimitEndsTheCallWithResourceExhausted`), and a stalled one resets the
    stream (`Http2RequestFlowControlTest#aStalledGrpcWebTextBodyIsResetAfterTheReadTimeout`). Cost:
    large text-mode uploads need a larger `maxRequestSize`;
  - a stream gets a single RST_STREAM: `writeRstStream` checks and sets `resetSent` under the
    stream's reset lock, so when an early response's `RST_STREAM(NO_ERROR)` and the cap's
    `RST_STREAM(CANCEL)` race, the second is a no-op (RFC 9113 §5.1). This covers every reset path
    (`NO_ERROR`, `CANCEL`, `STREAM_CLOSED`, `FLOW_CONTROL_ERROR`; `Http2StreamResetOnceTest`);
  - the application's `Body.release()` is no longer run under the stream's reset lock: a reset
    releases the response body after letting the lock go. It still runs on the thread that resets,
    the connection thread included.
- **Related**: Foy BUG-20261011-11 (`foy/BUG.md`), which CHAPPE-020, CHAPPE-021 and this entry fix on
  the chappe side. That entry is closed from Foy, once Foy builds against a chappe carrying them.

---

## CHAPPE-024 — the HTTP/2 stream window reopened on receipt, so a stream's buffer was unbounded

- **Date**: 2026-10-11
- **Status**: FIXED (commits `fix(http): open the HTTP/2 stream window as the request body is read (CHAPPE-024)`
  and `fix(http): bound an HTTP/2 header block at the max header list size (CHAPPE-024)`, branch
  `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`h2/Http2Connection`, `h2/Http2Stream`, `h2/Http2BodyInputStream`)
- **Symptom**: `handleData` sent the stream WINDOW_UPDATE as DATA arrived, not as the handler read it.
  A handler that did not read let the client push without limit into the stream's unbounded queue
  (heap). The stream window was not enforced either: DATA past it was accepted. DATA padding was never
  credited back, and `readTimeout` did not bound an HTTP/2 body read. Found on the way:
  `Http2BodyInputStream.read(b, off, 0)` blocked until the next DATA frame instead of returning 0, so
  `InputStream.readNBytes(n)`, which asks for zero bytes once its buffer is full, hung on a body that
  had not ended.
- **Minimal reproduction**: `chappe-tests/.../Http2RequestFlowControlTest#theStreamWindowReopensOnlyAsTheHandlerReadsTheBody`
  (a WINDOW_UPDATE for the stream came before any read).
- **Cause**: flow control was written for throughput (credit on receipt), with no back-pressure.
- **Fix**: `Http2BodyInputStream` reports what it consumes; `Http2Stream.bodyBytesConsumed` sends the
  stream WINDOW_UPDATE once half the window is pending. Padding is credited at receipt. DATA past the
  stream window is a stream error `FLOW_CONTROL_ERROR`; DATA past the connection window, on any stream
  (served, reset or closed), is a connection error `FLOW_CONTROL_ERROR`. The connection window is still
  credited on receipt, so an unread stream never blocks the others; a connection buffers at most
  `MAX_CONCURRENT_STREAMS` (100) × 64 KiB. A body read waits at most `readTimeout` for the next DATA
  frame, then throws `SocketTimeoutException` (the HTTP/2 side of CHAPPE-022); the wait is a timed
  poll of the stream's queue, with no timer thread, and returns at once when a chunk is queued. A call
  the router sends to a gRPC handler (`Router.grpc` / `grpcWeb`, i.e. a `GrpcDispatch` /
  `GrpcWebDispatch` answer) is exempt (ruling F-04): a client or bidi streaming call may pause for as
  long as it likes. The exemption is decided at dispatch, never from the client's `content-type`,
  which would let any client switch the timeout off on any handler. No WINDOW_UPDATE follows a
  RST_STREAM this endpoint sent on the stream (§5.1): both are written under a per-stream lock. A
  read of zero bytes returns 0 at once.
- **Same class, header blocks (CONTINUATION flood, CVE-2024-27316 class)**: a header block (HEADERS
  plus its CONTINUATION frames) was accumulated without bound until END_HEADERS; `HpackDecoder`
  checks `maxHeaderListSize` only once the block is complete. A client that never set END_HEADERS
  grew the heap at will, on a served stream and, since CHAPPE-023 decodes their blocks, on a refused
  or reset stream too. Kept under this id rather than a new one: CHAPPE-026 and later are reserved for
  the next PR. Reproduction: `chappe-tests/.../Http2HeaderBlockLimitTest` (no GOAWAY, the server kept
  reading). Fix: before a fragment is buffered, a block that would pass the advertised
  `SETTINGS_MAX_HEADER_LIST_SIZE` (8,192 bytes) is a connection error `ENHANCE_YOUR_CALM`. RFC 9113
  §10.5.1 requires a block to be processed unless the connection is closed, and it cannot be decoded
  piecemeal here, so the connection is closed; §10.5 names `ENHANCE_YOUR_CALM` for such abuse, and
  the HPACK decoder already uses it for a decoded list past the same size. It is neither a
  `COMPRESSION_ERROR` (the HPACK is not malformed) nor a `PROTOCOL_ERROR` (the framing is valid).
- **Follow-ups (open)**:
  - (a) (FIXED in CHAPPE-029) HTTP/2 writes had no `writeTimeout` (it bounded HTTP/1.1 only). A
    peer that stopped reading its socket could block any HTTP/2 write indefinitely, and with it the
    stream WINDOW_UPDATE a body read sends: a request body read could block behind it, beyond
    `readTimeout`. Each flush is now bounded by `writeTimeout`.
  - (b) (FIXED in CHAPPE-032) The HTTP/2 header-list limit was a fixed 8,192 bytes
    (`Http2Settings.DEFAULT`), not derived from `ServerConfig.maxHeaderSize`, and past it the
    connection ended with `GOAWAY(ENHANCE_YOUR_CALM)`, which cut every other stream. The limit is now
    derived from `maxHeaderSize`, a list past it gets `431` on its stream, and only the hard caps end
    the connection.
  - (c) Once a stream id has been evicted from the ring of the last 256 reset or refused ids
    (`ResetStreams`, CHAPPE-023), each DATA frame the client still sends on it is answered with its
    own `RST_STREAM(STREAM_CLOSED)`: one frame out for each frame in. The client pays for it in
    connection window, but nothing stops it. Fix: answer such a stream once, or count these resets
    and end the connection with `GOAWAY(ENHANCE_YOUR_CALM)` past a threshold.
  - (d) HEADERS that arrive on a live stream after its END_STREAM (a second header block that is not
    trailers) are not answered with `STREAM_CLOSED` as RFC 9113 §5.1 requires for a half-closed
    (remote) stream. Pre-existing, not changed by this PR. Fix: check `remoteEnded` when a header
    block completes on a known stream.

---

## CHAPPE-023 — HTTP/2 frames that follow an early response tear the whole connection down

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): reset an unread HTTP/2 request body and ignore late frames (CHAPPE-023)`,
  branch `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`h2/Http2Connection`, new `h2/ResetStreams`)
- **Symptom**: when a handler answered before the end of its request body, the stream was removed
  after the response and no RST_STREAM was sent. The client kept uploading, and its next DATA frame
  (or its trailers) hit `DATA for unknown stream` / `Invalid stream ID`: `GOAWAY(PROTOCOL_ERROR)`,
  every other stream of the connection cut. The same happened to DATA the client had sent on a stream
  the server refused (`REFUSED_STREAM`) or reset for flow control. The header block of a refused stream
  was never decoded, so a block inserting into the HPACK dynamic table desynchronised the connection.
  DATA padding was not counted in flow control, so a long padded upload stalled.
- **Minimal reproduction**: `chappe-tests/.../Http2EarlyResponseTest#lateDataOnTheResetStreamIsIgnoredButCountsAgainstTheConnectionWindow`
  and `#aRefusedStreamKeepsTheConnectionAndTheHpackContext` (GOAWAY before the fix);
  `Http2PaddedDataFlowControlTest#aPaddedUploadLargerThanTheWindowCompletes` (stall before the fix).
- **Cause**: `dispatchStream` removed the stream without telling the client; every frame on a stream
  missing from `streams` was a connection error.
- **Fix**: after a complete response, a stream whose request END_STREAM has not arrived is reset with
  `RST_STREAM(NO_ERROR)` (RFC 9113 §8.1). The ids of the last 256 streams the server reset or refused
  are remembered: DATA on them is ignored but counted against the connection window, and their HEADERS
  and CONTINUATION blocks are decoded and dropped (§5.1). DATA on another closed stream, or on a stream
  whose request already ended (half-closed remote), is a stream error `STREAM_CLOSED` (§5.1, §6.1);
  DATA on stream 0 or a stream never opened stays a connection error. The flow-controlled length of a
  DATA frame now includes its padding.

---

## CHAPPE-022 — ServerConfig.readTimeout is never applied

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): apply readTimeout to HTTP/1.1 request body reads (CHAPPE-022)`,
  branch `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`HttpConnection`, new `TimedReadChannel`, `SslHandler`), `chappe-api` (Javadoc)
- **Symptom**: `Server.Builder.readTimeout(Duration)` was stored and never read. A request body read
  blocked for as long as the client sent nothing: a stalled upload pinned the handler, and the drain
  of an unread body held the connection until the client closed it.
- **Minimal reproduction**: `chappe-tests/.../RequestBodyReadTimeoutTest#aStalledContentLengthBodyFailsTheReadAfterTheReadTimeout`
  (`Content-Length: 10`, 3 bytes sent: the handler waited forever).
- **Cause**: body streams read the raw channel. `SO_TIMEOUT` does not apply to channel reads, and only
  the idle wait was bounded (CHAPPE-005).
- **Fix**: body streams read their channel through `TimedReadChannel`, below the
  `RequestBodyInputStream`, so the wire-byte drain budget of CHAPPE-021 still applies. Bytes chappe
  already holds (the parse buffer, or decrypted bytes held by the `SslHandler`) take no timer. Any
  other read arms a deadline (a compare-and-set) that one watchdog virtual thread per connection
  follows; no thread is started per read, and the socket's blocking mode is never switched (that
  would take the write lock: a body read would wait behind a blocked response write, full duplex).
  A timeout too large for nanoseconds is saturated instead of failing the connection. At the
  deadline the connection is closed and the read throws `SocketTimeoutException`; zero or negative
  disables the bound. The HTTP/2
  counterpart is CHAPPE-024.
- **Found while fixing**: over TLS, once the connection was closed under the handler,
  `SslHandler.write` returned `0` (the engine's outbound side is done) instead of failing, so the
  response writer looped until `writeTimeout` (30 s) and the connection thread outlived the close.
  It now throws `ClosedChannelException` when the closed engine refuses bytes
  (`TlsLingeringCloseTest#aStalledBodyOverTlsFailsTheReadAfterTheReadTimeout` asserts a prompt stop).
- **Also in this commit (CHAPPE-021 follow-ups)**: `ServerConfig` refuses a negative `maxDrainSize`
  in its canonical constructor too; `HttpBodyReader.drain` takes a `RequestBodyInputStream`, so no
  body stream reaches the drain without the wire-byte hook.
- **Follow-ups (open)**:
  - (a) `BoundedWrites`, which applies `writeTimeout` to HTTP/1.1 response writes (pre-existing, not
    changed by this PR), starts one virtual thread per bounded write, where `TimedReadChannel` arms a
    deadline that one watchdog per connection follows (ruling F-05 for reads). A response written in
    many small writes starts as many threads. Fix: give writes the same per-connection deadline and
    watchdog.

---

## CHAPPE-021 — the drain of an unread request body has no bound

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): bound the drain of an unread request body (CHAPPE-021)`,
  branch `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`HttpBodyReader`, `HttpConnection`, `RequestBodyInputStream`,
  `ChunkedInputStream`), `chappe-api` (`ServerConfig`, `Server.Builder`), `chappe-core`
  (`ChappeServerBuilder`)
- **Symptom**: when a handler returned without reading its request body, `HttpBodyReader.drain` read
  the rest before the next request, with no byte bound. A client that kept sending a chunked body held
  the connection and its virtual thread for as long as it sent; a `Content-Length` body up to
  `maxRequestSize` (10 MiB) was pulled in full only to reuse the connection. The same unbounded drain
  ran before a WebSocket or generic upgrade. Seen from Foy as BUG-20261011-11.
- **Minimal reproduction**: `chappe-tests/.../UnreadBodyDrainTest#anEndlessChunkedUploadIgnoredByTheHandlerIsCutOff`
  (the client never reached the end of the connection while it uploaded).
- **Cause**: `drain(InputStream)` read to `-1`, without a budget.
- **Fix**: new `ServerConfig.maxDrainSize` (`Server.Builder.maxDrainSize(long)`, default 1 MiB, the
  same budget as the lingering close). `drain(InputStream, long)` returns `false` past it, and the
  connection closes gracefully instead (lingering close), after the response; an upgrade is refused
  the same way, without its `101`. The budget counts wire bytes: a chunked body counts its size lines,
  extensions, CRLFs and trailers (`RequestBodyInputStream.limitRemainingWireBytes`), and the unread
  rest of a chunk the handler started counts too, so framing alone cannot outlast it. A failed read
  during the drain ends it and closes the connection.
- **Related**: Foy BUG-20261011-11 (`foy/BUG.md`), closed from Foy once it builds against this fix.

---

## CHAPPE-020 — a chunked request body is not capped by maxRequestSize

- **Date**: 2026-10-11
- **Status**: FIXED (commit `fix(http): cap chunked request bodies at maxRequestSize (CHAPPE-020)`,
  branch `pr/ybl/chappe-request-body-bounds`)
- **Module**: `chappe-http` (`ChunkedInputStream`, `HttpConnection`), `chappe-api`
  (`RequestBodyTooLargeException`)
- **Symptom**: `maxRequestSize` refused a `Content-Length` above it with a `400` (RFC 9110 §15.5.14
  calls for `413 Content Too Large`), and a chunked body was decoded to its end whatever its size. A
  handler reading it (`readAllBytes`) buffered all of it, and chappe's own drain of an unread body
  read all of it before the next request.
- **Minimal reproduction**: `chappe-tests/.../ChunkedBodyLimitTest#aChunkedBodyOverTheLimitFailsTheReadAndClosesTheConnection`
  (`maxRequestSize(1024)`, three 400-byte chunks: the handler read 1,200 bytes and the pipelined
  request behind the body was answered).
- **Cause**: `setupBody()` passed no limit to `HttpBodyReader.chunked`, and `ChunkedInputStream` had
  no counter.
- **Fix**: `ChunkedInputStream` counts the body as it is on the wire against `maxRequestSize`: chunk
  data (counted when its size line is read), size lines with their leading zeros and extensions,
  CRLFs and the trailer section. A chunk that would take the body past the cap fails the read with
  the new `RequestBodyTooLargeException` (an `IOException` carrying `limit()`), before any of its
  data is read; so does a framing byte past the cap, which bounds an endless extension or trailer
  (`ChunkedBodyLimitTest#chunkFramingOverheadAloneCanExceedTheLimit`,
  `#anEndlessChunkExtensionIsCountedAgainstTheLimit`, `#anEndlessTrailerLineIsCountedAgainstTheLimit`).
  Whatever the cap, one chunk-size line (extensions included) or one trailer line is bounded by
  `ChunkedInputStream.MAX_CHUNK_LINE_LENGTH` = 8192 bytes, the default `maxHeaderSize` (chappe has no
  per-line header limit to reuse), so the trailer parser never buffers a line without bound
  (`#aChunkExtensionLongerThanTheLineLimitFailsTheRead`, `#aTrailerLineLongerThanTheLineLimitFailsTheRead`).
  A failed read is final: every later read rethrows the same exception instead of parsing the refused
  chunk's data as size lines (`#aReadAfterTheCapFailureRethrowsIt`). The body stream is then
  `failed()`, so the connection closes with a lingering close and reads no other request
  (CHAPPE-013, CHAPPE-014). A
  `Content-Length` above `maxRequestSize` is now answered `413` instead of `400`
  (`ChunkedBodyLimitTest#aContentLengthOverTheLimitIsAnswered413BeforeTheHandlerRuns`,
  `Http11StatusCodesTest#payloadTooLarge413`). The body is now set up before `Expect: 100-continue`
  is answered, so a refused `Content-Length` gets its `413` (or `400`) instead of `100 Continue`
  first (RFC 9110 §10.1.1;
  `ChunkedBodyLimitTest#anExpectContinueWithAContentLengthOverTheLimitGets413Without100Continue`).
  Cost: a body near the cap with heavy chunk overhead trips slightly earlier than its data alone
  would. A `RequestBodyTooLargeException` that escapes the handler, as is or as a cause, or after a
  read of this body threw one, is answered `413` instead of `500`, as over HTTP/2 (CHAPPE-025): the
  response is not committed yet at that point. The connection still closes after it
  (`#aCapFailureEscapingTheHandlerIsAnswered413AndClosesTheConnection`,
  `#aWrappedCapFailureEscapingTheHandlerIsAnswered413`). A handler that catches the exception keeps
  its own response over HTTP/1.1, where HTTP/2 replaces it with the `413`. A cap failure during the
  response write (a live response body reading the request) closes the connection, as before.
- **Related**: Foy BUG-20261011-11 (`foy/BUG.md`), closed from Foy once it builds against this fix.

---

## CHAPPE-019 — Filter.addHeaderIf and Filter.gzip drop the response trailers

- **Date**: 2026-10-11
- **Status**: FIXED on `fix/018-019-h2-headers-trailers`: `Filter.withHeaders` returns a response delegating `trailers()` to the original, so they are still computed after the body (`FilterTrailersTest`)
- **Module**: `chappe-api` (`Filter`)
- **Symptom**: `Filter.addHeaderIf` (so `addHeader` and `addHeaderIfEnv`) and `Filter.gzip` rebuild
  the response with `Response.builder().status().headers().body()`. The rebuilt response has no
  trailers, so a handler's `Response.trailers()` (gRPC-style status trailers, Servlet trailer
  fields) is silently lost behind these filters. A trailer supplier computed after the body is lost
  too, since the builder only takes static trailers.
- **Minimal reproduction**: not written yet. Shape: `Filter.addHeader("X", "1")` around a handler
  returning a chunked body with `.trailer("t", "v")`; the HTTP/1.1 trailer section is empty.
- **Cause hypothesis**: the filters copy status, headers and body only.
- **Fix**: none yet. Option: wrap the inner response (a delegating `Response` overriding
  `headers()`, and `body()` for gzip) instead of rebuilding it, so `trailers()` is still called
  lazily on the original.

---

## CHAPPE-018 — HTTP/2 responses keep connection-specific headers and padded values

- **Date**: 2026-10-11
- **Status**: FIXED on `fix/018-019-h2-headers-trailers`: `HpackEncoder` drops the connection-specific fields (and `te` other than `trailers`) from response headers and trailers, and trims surrounding SP/HTAB from values (`HpackEncoderResponseFieldsTest`)
- **Module**: `chappe-http` (`h2/Http2Connection`, `h2/HpackEncoder`)
- **Symptom**: on the response side, HTTP/2 sends whatever header fields the application set:
  - connection-specific fields (`Connection`, `Keep-Alive`, `Proxy-Connection`,
    `Transfer-Encoding`, `Upgrade`) are encoded as is. RFC 9113 §8.2.2 makes a message carrying
    them malformed, and strict clients reset the stream;
  - a value with leading or trailing SP or HTAB is sent as is; RFC 9113 §8.2.1 makes it
    malformed too.
  `FORBIDDEN_HEADERS` in `Http2Connection` is applied to requests only. CHAPPE-008 made the
  values one byte per char without CR, LF or NUL, but not these two rules.
- **Minimal reproduction**: not written yet. Shape: a handler returning
  `Response.builder().header("Connection", "close").header("X", " padded ").build()` over h2c;
  the HEADERS frame carries `connection: close` and `x:  padded `.
- **Cause hypothesis**: the encoder was written for well-formed HTTP/1.1-style headers.
- **Fix**: none yet. Options: drop the connection-specific fields when encoding a response (and
  `te` unless it is `trailers`), and trim (or refuse with a 500) values with surrounding
  whitespace.

---

## CHAPPE-017 — an HTTP/2 response body failing mid-stream left the client stream hanging

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): reset an aborted HTTP/2 stream and fail a cut request body`,
  branch `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-http` (`h2/Http2Connection`)
- **Symptom**: when the response body threw while being sent (a live body the application
  aborted: Foy on a late exception, an async timeout on a committed response, a short
  Content-Length), `dispatchStream` only closed the stream locally. No RST_STREAM and no
  END_STREAM reached the client, which waited for the end of the stream until its own timeout.
- **Minimal reproduction**: `chappe-tests/.../Http2StreamAbortTest#aResponseBodyFailingMidStreamResetsTheStream`
  (a body yielding one byte, then throwing; before the fix the client read timed out).
- **Cause**: the `IOException` catch of `dispatchStream` sent nothing.
- **Fix**: unless the stream was already cancelled (peer reset, connection gone: RFC 9113 §5.4.2),
  the server sends `RST_STREAM(INTERNAL_ERROR)`. The HTTP/1.x counterpart aborts the connection.

---

## CHAPPE-016 — an HTTP/2 request body could be lost when its DATA frame beat the dispatch

- **Date**: 2026-10-10
- **Status**: FIXED (same commit as CHAPPE-017)
- **Module**: `chappe-http` (`h2/Http2Connection`)
- **Symptom**: a `POST` whose HEADERS frame had no END_STREAM, followed at once by a DATA frame with
  END_STREAM, sometimes reached the handler with an empty body.
- **Minimal reproduction**: `chappe-tests/.../Http2StreamAbortTest#aRequestBodyEndedByEndStreamReadsToTheEnd`
  (intermittent: it failed with `body:` instead of `body:abc` during the CHAPPE-015 work).
- **Cause**: the dispatch thread decided whether a body exists from `stream.state() == OPEN`. The
  connection thread could already have processed the DATA frame with END_STREAM, which
  half-closes the stream, so the body was never attached.
- **Fix**: the body presence is decided on the connection thread from the HEADERS frame
  (`!headersEndStream()`), and passed to the dispatch.

---

## CHAPPE-015 — an HTTP/2 stream reset or a lost connection read as a clean end of the request body

- **Date**: 2026-10-10
- **Status**: FIXED (same commit as CHAPPE-017)
- **Module**: `chappe-http` (`h2/Http2Stream`, `h2/Http2BodyInputStream`)
- **Symptom**: `Http2Stream.cancel()` (RST_STREAM from the peer, end of the connection) signalled
  END_STREAM, so `Http2BodyInputStream` returned `-1`: a cut body read as a whole, shorter body.
  The HTTP/2 counterpart of CHAPPE-011/012. In Foy, a ReadListener got `onAllDataRead` instead of
  `onError`.
- **Minimal reproduction**: `chappe-tests/.../Http2StreamAbortTest#aRequestBodyCutByAStreamResetFailsTheRead`
  and `#aRequestBodyCutByTheEndOfTheConnectionFailsTheRead` (`body:abc` before the fix).
- **Cause**: cancellation reused the END_STREAM signal.
- **Fix**: `cancel()` wakes the reader with a sentinel without marking END_STREAM; a read on a
  cancelled stream with no END_STREAM received throws `IOException`. A normal END_STREAM still
  reads `-1`, also when the stream is cancelled after the whole body arrived.

---

## CHAPPE-014 — a connection closed after a failed body read skips the lingering close

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): close gracefully after a failed request body read`, branch
  `pr/ybl/chappe-008-014`)
- **Module**: `chappe-http` (`HttpConnection`)
- **Symptom**: after a request body read fails, the connection closes with `lingerOnClose = false`
  (CHAPPE-013). The failure can be a truncated body, a reset, or an interrupt that closed the
  channel, for example Foy handing the body back from a ReadListener pump once the response is
  written. A client still uploading can then get a TCP RST, and the RST may discard the response
  it has not read yet (RFC 9112 §9.6). Over TLS, close_notify is not sent either. When an
  interrupt closed the channel, a half-close and a linger are no longer possible on it.
- **Minimal reproduction**: `chappe-tests/.../LingeringCloseTest` and `TlsLingeringCloseTest`:
  a `POST` with a chunked body that fails on its first byte (`Z0\r\n\r\n`) followed by 64 KiB
  the server never reads.
  - `#responseSurvivesAFailedBodyReadWithUnreadUploadBytes`: the handler reads the body, catches
    the failure and answers `read failed`.
  - `#responseSurvivesAFailedBodyDrainWithUnreadUploadBytes`: the handler ignores the body, and the
    connection's own drain of it fails. That drain failure went to the "lost connection" catch,
    with no linger either.
  - `#anUploaderStillSendingAfterAFailedBodyReadGetsTheResponseAndAnOrderlyClose` (plaintext): the
    client keeps sending for 500 ms (each chunk holds a whole `GET /smuggled` request), then reads.
  Before the fix the plaintext client read failed with "Connection reset", and the TLS client
  write failed with "Broken pipe".
- **Cause**: the failed-body-read paths (after the response, before an upgrade, and a failing
  drain) closed the socket outright with request bytes still unread.
- **Fix**: those paths set `lingerOnClose = readChannel.isOpen()`. The existing lingering close
  then runs: the response is written first, then a half-close (plaintext) or close_notify and a
  half-close (TLS), then input is read and discarded for at most 2 s or 1 MiB, then the socket is
  closed. The lingering drain only discards bytes, so CHAPPE-013 still holds: no next request is
  ever parsed, no upgrade head is written (`InterruptedBodyReadTest` and
  `UpgradeAfterFailedBodyReadTest` stay green). A drain that fails now takes the same path instead
  of the "lost connection" one. Each close_notify write is bounded by `writeTimeout`
  (review follow-up): a client that keeps uploading but never reads fills the send buffer, and the
  unbounded write could have held the virtual thread and the socket forever. `SslHandler.close()`,
  used by the non-lingering close paths, bounds its close_notify writes the same way.
- **Residual**: when an interrupt already closed the channel (`InterruptibleChannel` semantics),
  nothing can be done on that socket: it closes at once, as before. The fix for that case
  belongs to the caller: hand the body back without interrupting a thread blocked in a read
  (Foy's ReadListener pump).

---

## CHAPPE-013 — an interrupted body read left stale bytes readable, parsed as a next request

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): never parse a request from a failed body read`, branch
  `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-http` (`ChunkedInputStream`, `FixedLengthInputStream`, `HttpConnection`,
  `HttpRequestParser`, `h2/Http2FrameReader`, `h2/Http2Connection`, `ws/WebSocketFrameReader`)
- **Symptom** (request smuggling): every buffer refill was `compact(); channel.read(); flip();`
  without a `finally`. A read that threw skipped the `flip()`, which left the buffer at position 0
  with limit = capacity, so the stale bytes of earlier reads read as unread data. Such reads
  include a reset, a watchdog close, or an interrupt that closed the channel; the interrupt is how
  Foy hands a request body back from its ReadListener pump. The sequence was:
  1. A body read on another thread was interrupted after the response was written.
  2. The connection drained the stale bytes as the rest of the body.
  3. `open` was still true and `awaitNextRequest()` saw `readBuffer.hasRemaining()`.
  4. The parser read stale body bytes as a next request, and the handler ran a request embedded
     in the previous body (over TLS too).
- **Minimal reproduction**: `chappe-tests/.../InterruptedBodyReadTest`:
  1. `POST` with `Content-Length: n + 4`, whose body is `AAAA` followed by a whole
     `GET /smuggled` request.
  2. The handler reads those bytes on a second thread, which then blocks for more.
  3. The response body's `release()` interrupts that thread.
  Before the fix, `/smuggled` was dispatched.
- **Cause hypothesis**: the buffer state was not restored on a failed read, and the connection
  kept parsing after a failed body read.
- **Fix** (defence in depth):
  - every compact/read/flip goes through `ReadBuffers.compactAndRead` or flips in a `finally`:
    body readers, request parser, idle probe and idle wait, HTTP/2 frame reader and preface,
    WebSocket frame reader;
  - the body streams extend `RequestBodyInputStream`, which records any failed read;
  - after the handler, a failed body read or a closed read channel closes the connection: no
    drain, no next request.
  - the upgrade paths (`WebSocketUpgrade`, `ConnectionUpgrade`) apply the same guard before
    their drain: the connection closes, with no upgrade head and no hand-over
    (`chappe-tests/.../UpgradeAfterFailedBodyReadTest`: a chunked body `Z0\r\n\r\n` failed on
    `Z`, then a drain ended it cleanly and the upgrade ran on a misaligned stream).

---

## CHAPPE-012 — a Content-Length request body cut short reads as a whole, shorter body

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): a fixed-length body cut short fails the read`, branch
  `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-http` (`FixedLengthInputStream`)
- **Symptom**: when the connection ended before `Content-Length` bytes arrived, both read methods
  returned `-1`, so a handler took a truncated body for a complete one (Foy fired
  `ReadListener.onAllDataRead` instead of `onError`). Same defect as CHAPPE-011 for chunked bodies.
- **Minimal reproduction**: `chappe-tests/.../FixedLengthRequestBodyTest`: `Content-Length: 10`,
  `Hello` (or `Hel`) then a half-close; `readAllBytes()` returned `Hello`, the byte loop `Hel`.
- **Cause hypothesis**: a failed `refill()` was mapped to `-1` with bytes still expected.
- **Fix**: both read methods throw `EOFException` while Content-Length bytes are still missing.

---

## CHAPPE-011 — a chunked request body cut inside a chunk reads as a whole, shorter body

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): a chunked body cut inside a chunk fails the read`, branch
  `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-http` (`ChunkedInputStream`)
- **Symptom**: when the connection ended inside a chunk's data, the body stream reported a normal
  end of stream (`-1`). The handler took the truncated body for a complete one (Foy fired
  `ReadListener.onAllDataRead` instead of `onError`). A cut inside a chunk-size line already threw.
- **Minimal reproduction**: `chappe-tests/.../ChunkedTransferTest.aBodyTruncatedInsideAChunkFailsTheRead`:
  the client sends `5\r\nHello\r\n3\r\nab` and half-closes; `readAllBytes()` returned `Helloab`.
- **Cause hypothesis**: `read()` and `read(byte[], int, int)` mapped a failed `ensureData()` to `-1`.
- **Fix**: both throw `EOFException` when the connection ends with chunk data still expected.

---

## CHAPPE-010 — a chunked request body read waits for the next chunk instead of returning the one that arrived

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): return each request chunk as it arrives`, branch
  `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-http` (`ChunkedInputStream`)
- **Symptom**: `read(byte[], int, int)` on a chunked request body kept decoding chunks until `len`
  bytes were read or the body ended. Once a chunk was consumed it blocked on the socket for the next
  chunk size, although it already had bytes to return. A streaming reader (Foy's `ReadListener`
  pump) saw `Hello` and `World`, sent one second apart, as a single `HelloWorld` read one second
  late (TCK `ReadListenerTests.nioInputTest`).
- **Minimal reproduction**: `chappe-tests/.../ChunkedTransferTest.aReadReturnsTheArrivedChunkWithoutWaitingForTheNext`:
  the client sends `5\r\nHello\r\n` and sends the rest only after the handler's first
  `read(buf, 0, 1024)` returned; it timed out after 5 s.
- **Cause hypothesis**: the read loop ran until `totalRead == len`, through chunk boundaries and
  socket reads.
- **Fix**: a read returns at the end of each chunk, and never blocks on the socket once it has
  bytes to return. The fixed-length and HTTP/2 body streams already returned what was available.

---

## CHAPPE-009 — a response body is never closed when it is not read to the end (live producers hang)

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(http): close the response body on every exit`, branch
  `pr/ybl/servlet-streaming-upgrade`)
- **Module**: `chappe-api` (`Body`), `chappe-http` (`HttpConnection`, `h2/Http2Connection`, `h2/Http2Stream`)
- **Symptom**: the response body stream was closed only by the try-with-resources around the body
  read. It was never closed when chappe did not reach that read or stopped short of EOF:
  - HTTP/1.1, writing the head fails (a client gone, the head larger than the write buffer);
  - HTTP/1.1, the body is suppressed (HEAD, 204, 304);
  - HTTP/2, the HEADERS write fails, or the peer resets the stream (RST_STREAM) before or while
    the body is sent (chappe kept sending, then waited for a window that never comes);
  - HTTP/2, the connection ends while a stream sends its body.
  A live body (an `InputStream` fed by a producer thread, such as Foy's servlet output pipe or a
  `PipedInputStream`) then left its producer blocked forever on a full buffer.
- **Minimal reproduction**: `chappe-tests/.../ResponseBodyReleaseTest.java`. A handler returns
  `Body.of(stream, -1)` over a stream that yields nothing until closed. For the four cases (HEAD;
  RST-closed client and a 512 KiB head; HTTP/2 RST_STREAM; HTTP/2 client gone), the stream was
  never closed within 5 s.
- **Cause hypothesis**: the body's lifetime was tied to the read loop, not to the exchange.
- **Fix**:
  - New `Body.release()` default method (no-op by default; `InputStreamBody` closes its stream,
    `OutputStreamBody` closes the pipe it handed out).
  - HTTP/1.1 releases the handler's response body in a `finally` around everything that follows the
    handler call.
  - HTTP/2 releases it in `dispatchStream`'s `finally` and attaches it to the stream:
    - `Http2Stream.cancel()` (RST_STREAM, connection close) releases the body and wakes a sender
      parked on the stream window;
    - the connection-window waiters are woken too;
    - `waitForSendWindow` ends with an `IOException` for a cancelled stream;
    - `sendResponse` sends nothing for a stream reset before its HEADERS (checked before HPACK
      encoding, so the dynamic table never records an unsent block).

---

## CHAPPE-008 — HTTP/1.1 writer truncates header chars to one byte (header injection)

- **Date**: 2026-10-10
- **Status**: FIXED (trailers and the upgrade head in `pr/ybl/servlet-streaming-upgrade`; ordinary
  headers, HTTP/2 and the API in commit `fix(http): validate response header fields everywhere`,
  branch `pr/ybl/chappe-008-014`)
- **Module**: `chappe-api` (`Response.Builder`, `Filter`, `WebSocketUpgrade`, `ConnectionUpgrade`,
  `GrpcWebBufferedCall`, new `internal.HeaderFields`), `chappe-http` (`HttpResponseWriter`,
  `HttpConnection`, `h2/HpackEncoder`, `h2/Http2Connection`, `grpc/GrpcCallImpl`,
  `grpc/GrpcWebCallImpl`)
- **Symptom**: `putAsciiString` casts each `char` of a header name or value to a `byte`, so a char
  above U+00FF loses its high byte. U+010D and U+010A become CR and LF on the wire, so a value such as
  `"ačĊSet-Cookie: a=b"` injects a header line (response splitting). Names and values are
  not validated at all, so plain CR, LF and NUL go through as well. HTTP/2 encoded values with
  `getBytes(ISO_8859_1)`: a char above U+00FF became `?`, and CR, LF and NUL went through (malformed
  per RFC 9113 §8.2.1, dangerous behind an HTTP/2-to-HTTP/1.1 proxy).
- **Minimal reproduction**: a handler returning
  `Response.builder().header("X", "ačĊSet-Cookie: a=b").build()`. The raw response then
  carries a separate `Set-Cookie: a=b` line. Regression tests:
  `chappe-tests/.../ResponseHeaderValidationTest` (16 tests; before the fix 14 failed: the builder
  accepted every invalid field, HTTP/1.1 answered `200` with the injected line, HTTP/2 sent
  `x-evil: a??b`, a `:status` pseudo-header from the application, and invalid trailers).
- **Cause hypothesis**: the writer assumes the application hands it ASCII header text.
- **Cross-reference**: foy `BUG-20261009-11`. Foy already rejects CR, LF, NUL and chars above U+00FF
  before they reach chappe (foy 2f7fcf0), so Servlet applications are covered. Other chappe users
  are not.
- **Investigations**:
  - 2026-10-10 (Foy Phase 5, task 5.2): response trailers are validated before writing. Names must be
    RFC 9110 §5.6.2 tokens. Values may contain only field-vchar, obs-text, SP and HTAB, so nothing
    above U+00FF gets through. See `ResponseTrailersHttp11Test.trailerValueAboveLatin1IsDropped`. The same
    check, or a 500 for an invalid header, still has to be applied to ordinary headers in `write()`.
    That was deliberately left out of this task.
  - 2026-10-11: ordinary headers fixed.
- **Fix**: one rule, in `io.vidocq.chappe.api.internal.HeaderFields` (exported to
  `io.vidocq.chappe.http` only): a name is a token; a value holds only field-vchar, obs-text,
  SP and HTAB. It is checked in three layers:
  - **API, fail fast**: `Response.Builder.header/headers/trailer/trailers`, `Filter.addHeader*` (at
    filter creation), the `WebSocketUpgrade` subprotocol (a token), `GrpcCall.addHeader/addTrailer`
    (the three implementations) and `ConnectionUpgrade` (already) throw `IllegalArgumentException`.
    The message names the field (escaped) and never echoes the value. `Headers.builder()` stays
    unchecked: it also builds request headers and trailers parsed from the wire.
  - **HTTP/1.1 writer**: `checkHead` checks every header and a custom reason phrase before a byte
    is buffered. On failure `HttpConnection` logs a warning, answers `500` and closes. Trailers
    are still dropped. `putAsciiString` refuses a char above U+00FF with an `IOException` instead of
    truncating it. Each field is read once, checked and written from that same read (review
    follow-up): a custom `Headers` returning other text on a second iteration cannot slip CR LF
    through (`ResponseHeaderValidationTest#http11WritesTheFieldsItChecked`). A field found invalid
    after part of a very large head was flushed drops the connection instead of answering 500.
  - **HTTP/2**: `Http2Connection` answers `500` for an invalid header. `HpackEncoder.encode` checks
    every field of a one-read snapshot before encoding the first one, so a refusal leaves the
    dynamic table untouched and the encoded fields are the checked ones
    (`#http2EncodesTheFieldsItChecked`).
    `encodeTrailers` drops invalid trailers, as HTTP/1.1 does. A `RuntimeException` while sending
    now resets the stream instead of leaving it open.
  - There is no HTTP/3 (QPACK) code in chappe yet: nothing to fix there.

---

## CHAPPE-007 — `RobustnessTest.oversizedHeader` fails with "Connection reset by peer" (main red since 2026-09-21)

- **Date**: 2026-09-25
- **Status**: FIXED (`fix/lingering-close`, issue #19): lingering close in `HttpConnection`
- **Module**: `chappe-conformance` — `RobustnessTest.oversizedHeader` (test code)
- **Symptom**: the `build-and-deploy` run on `main` of 2026-09-21 (task 60868) fails with
  `RobustnessTest.oversizedHeader:197->write:237 » Socket Connection reset by peer`. Main has been red since then.
- **Minimal reproduction**: CI only so far, and not every run. The test sends a 16 KiB
  header value, which is larger than `maxHeaderSize`, then writes two more lines.
- **Cause hypothesis**: a race in the test. When the server has read enough to reject
  the oversized header, it may answer and close before the client has written
  `Connection: close` and the blank line. Those `write` calls sit **outside** the
  `try { … } catch (SocketException _)`, which covers `readResponse` only. The reset
  then escapes. The server's behaviour, a 431/400 or a closed connection, is what the test
  itself declares acceptable. Likely fix: move the writes inside the `try`.
- **Investigations**:
  - 2026-09-25: read the failing log (task 60868, runner `87c30ab4`) and the test source; line 197 is
    the `Connection: close` write. Not reproduced locally.
  - 2026-09-25: the root cause is the server's, not only the test's. `HttpConnection.run()` ends with
    `close()` while request bytes are still unread, so the TCP stack sends a RST, and the RST also destroys
    the response the client has not read. `LingeringCloseTest` shows it deterministically: the 431, a
    400 and a `Connection: close` 200 are all lost to `Connection reset`, on macOS and on Linux (Temurin
    25 container). Fixed with a lingering close (RFC 9112 §9.6): `shutdownOutput()`, then a bounded drain
    (2 s / 1 MiB) through `BoundedReads`, then `close()`. `RobustnessTest.oversizedHeader` passes unchanged.

## CHAPPE-006 — `TlsTest.requestCoalescedWithHandshakeFlightDoesNotHang` times out on the CI runners

- **Date**: 2026-09-25
- **Status**: FIXED (`fix/chappe-006-tls-timeout`): the bug was in the test's hand-driven TLS client, not in the server
- **Module**: `chappe-tests` — `TlsTest.requestCoalescedWithHandshakeFlightDoesNotHang` (CHAPPE-004 bug C regression test)
- **Symptom**: `execution timed out after 10000 ms` (`assertTimeoutPreemptively`) in
  `pr-validate` on PR #16, twice: 2026-09-25 07:08 (runner `6c935f1a`, task 63927) and 08:17
  (runner `ababeffb`, task 64135), both runners Forgejo runner v13.0.0. The PR changes docs only.
  The same suite passed on PR #15 on 2026-09-21 (task 60792, runner `6c935f1a`).
- **Minimal reproduction**:
  ```
  ./mvnw -o -pl chappe-tests -am install -Dtest=TlsTest -Dsurefire.failIfNoSpecifiedTests=false
  ```
  Passes 3/3 locally on `47ff813` (macOS arm64, Temurin 25). Fails on the Codefloe runners.
- **Cause hypothesis**: to investigate. There are two candidates:
  1. The test is too slow on a loaded runner: the handshake is driven by hand through `SSLEngine`, and the whole exchange is bounded by 10 s.
  2. A real return of the CHAPPE-004 bug C deadlock under the runners' TCP timing: a
     coalesced Finished + application record left in `netInBuffer` while the server blocks
     on `channel.read()`. A local pass does not rule this out, since loopback on macOS may
     not coalesce the same way. `fix: wire writeTimeout to bound a single blocking write (#13)`
     landed just before, but #15 passed after it.
  A thread dump on timeout would settle it.
- **Investigations**:
  - 2026-09-25: two CI failures on two runners, three local passes; logs read from the job logs API.
  - 2026-09-25: **reproduced locally in a Linux container** (`eclipse-temurin:25-jdk`, arm64, OrbStack):
    `TlsTest` alone, 8 runs from the reactor, timed out in 1 of the 8 runs on `main` (`8f1cbc4`) and in 1 of the 8 runs with the
    TLS lingering close of #21. The TLS lingering close does not change it. This is a separate
    issue, and macOS has not reproduced it so far. Next step: a thread dump on timeout
    (`HotSpotDiagnosticMXBean.dumpThreads`, which includes virtual threads) to see whether the
    server is stuck in `SslHandler` or the hand-driven client waits for a close that never comes.
  - 2026-09-25: **root cause found, and it is in the test, not in the server.** The test now dumps every thread,
    virtual ones included (`HotSpotDiagnosticMXBean.dumpThreads`), when it times out. The dump showed the
    server in `SslHandler.doHandshake` waiting for the client's second flight, and the test client still in
    **its own** handshake read. Tracing both sides showed the path. The client sometimes gets the whole
    server flight (ServerHello + ChangeCipherSpec + encrypted flight, 1284 bytes) in one read. It unwraps
    the ServerHello, and TLS 1.3 then asks for NEED_WRAP (its compatibility ChangeCipherSpec) with 1157
    server bytes still buffered. Back in NEED_UNWRAP, it called `channel.read()` before unwrapping those
    bytes, so it waited for bytes the server had already sent. This is the pattern of CHAPPE-004 bug C,
    on the client side. When the flight arrived in two reads (133 + 1151 bytes), the test passed. Fix: the
    client unwraps what is buffered first and reads only when the buffer is empty or the last unwrap
    underflowed. Linux container: 16/16 green, against 1 timeout in 8 before.

## CHAPPE-005 — Idle timeout was a silent no-op: idle keep-alive connections never closed

- **Date**: 2026-06-12
- **Status**: FIXED (`pr/ybl/forwarding-request` — `BoundedReads` watchdog)
- **Symptom**: `ServerConfig.idleTimeout` (default 60 s) had no effect — an
  idle keep-alive connection, or a client that connects and never sends a
  request (slowloris), held its connection (and virtual thread) forever.
  Discovered through the Servlet TCK 6.1.0 `TrailerTest`, whose client reads
  the response to EOF on a keep-alive connection and relies on the
  container's keep-alive timeout to close it (fixed upstream by switching to
  `Connection: close`, jakartaee/servlet commit `079ceb29cb`) — the foy TCK
  suite froze on it (foy BUG-20260611-01).
- **Minimal repro**: `nc <host> <port>` and send nothing, or one full request
  then nothing — the connection stayed open indefinitely.
- **Root cause**: the accept loop configured
  `clientChannel.socket().setSoTimeout(timeoutMs)`, but `SO_TIMEOUT` is a
  silent no-op for blocking `SocketChannel` reads (it only applies to
  `Socket.getInputStream()` reads) — a classic NIO trap. The intent existed,
  the mechanism never fired.
- **Fix**: `BoundedReads.readWithTimeout` — a virtual-thread watchdog closes
  the channel at the deadline, waking the blocked read
  (`AsynchronousCloseException`); `Selector.select` was rejected because it
  pins the carrier thread. Applied to the keep-alive wait in
  `HttpConnection.run()` (fast non-blocking probe first, so back-to-back
  traffic pays nothing) and to the first protocol-sniffing read in
  `ChappeServer.handleCleartextConnection`. TLS handshake reads are not
  bounded yet (follow-up if needed). Tests: `KeepAliveIdleTimeoutTest`.

---

## CHAPPE-004 — Intermittent HTTP `400 Bad Request` on `GET /` under concurrent reactor load
- **Date**: 2026-06-03 — **Status**: FIXED
- **Severity**: high (real server-side race — not a CLI-specific bug as first thought)
- **Surfaced by**: workspace-wide verification run (`./mvnw clean install` on `chappe`)

### RESOLUTION (2026-06-03)
The flake was NOT cross-server byte contamination (the early hypothesis below) and
NOT `SO_REUSEPORT`. It was **two independent partial-read bugs**, both timing/load
dependent, which is why the failing test mutated every run:

1. **HTTP/2 cleartext preface detected on a single `read()`**
   (`ChappeServer.handleCleartextConnection`). The 24-byte preface
   (`PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n`) was matched only if the *first* `channel.read()`
   returned ≥6 bytes. TCP may split the preface across segments under load, so a short
   first read mis-routed an h2c connection to the HTTP/1.1 parser, which then choked on
   the binary SETTINGS frame and closed mid-handshake → client saw `EOFException` /
   `400` in ~5 ms. **Fix**: loop reading until enough bytes to confirm/reject the preface
   prefix, bailing to HTTP/1.1 the moment a byte diverges (`matchesPrefacePrefix`).

2. **`SslHandler.readInternal` deadlock on handshake-coalesced application data**
   (the real cause of the *hangs*, proved by a `jcmd Thread.dump_to_file` virtual-thread
   dump showing the server VT parked in `SslHandler.read` → `channel.read`). When the
   client's first application bytes (the HTTP request) arrive in the same TCP segment as
   the final TLS handshake flight, `doHandshake()` leaves them compacted in `netInBuffer`.
   `readInternal()` called `channel.read()` *before* unwrapping that buffer, so a client
   that had sent its full request and was waiting for the response blocked the server
   forever. **Fix**: unwrap `netInBuffer` first; only `channel.read()` on `BUFFER_UNDERFLOW`.

Also removed `SO_REUSEPORT` (kept `SO_REUSEADDR`): harmless for `port=0` tests but a real
hazard for fixed-port deployments — a single-accept-loop server gains nothing from kernel
load-balancing and it would let two live `Server` instances share one port.

3. **Cross-PROCESS ephemeral-port collision on a wildcard `bind(0.0.0.0, 0)`**
   (found while validating — the "cross-server contamination" of the early hypothesis was
   in part this). A test server binding the IPv4 wildcard on an ephemeral port can be
   handed a port a *foreign process* already holds on `127.0.0.1`/`::1` (a different
   address family, so the two binds silently coexist — verified: `bind(0.0.0.0, P)`
   succeeds even when `P` is taken on loopback, with or without `SO_REUSEADDR`, whereas
   `bind(127.0.0.1, P)` correctly fails). A loopback client is then sometimes routed to
   the foreign socket — observed as a test receiving a `301` from an IDE's built-in web
   server (`server: IntelliJ IDEA`) and a `Invalid status line` from a local DB driver.
   **Fix**: for `port == 0`, probe `127.0.0.1:0` first to obtain a loopback-free port,
   then bind the real listener (on `config.host()`) to it (`ChappeServer.resolveBindPort`)
   (narrowed by CHAPPE-030 to wildcard hosts; a specific host binds `host:0` directly).
   `SO_REUSEADDR` is irrelevant to this and was left unconditional. Production fixed-port
   binds are unaffected.

**Validation**: 10/10 clean `./mvnw clean install` runs for the protocol fixes (0 RED,
0 HUNG; prior ~40% RED + ~25% HUNG), then 12/12 clean `chappe-tests` runs after the
port-collision fix (the foreign-process collision reproduced ~1 run in 5 before).
jstack/jcmd evidence captured during a live stall; bind semantics confirmed empirically.
**Note**: the fix v1 (close active client sockets in `stop()`, commit `7591765`) remains
valid defensive hardening but was not what closed this bug.

### Symptom
Running `./mvnw clean install` on the `chappe` reactor produces an intermittent failure that
*moves between tests* across runs:
- Run 1: `ServeCommandTest.servesIndexFromYamlConfig` → `expected: <200> but was: <400>`
- Run 2: `Http2GrpcTransportTest.unaryEcho` → `EOFException` at handshake
- Run 3: `ExtensionSpiTest.requestUriHasAuthorityFromHostHeader` → `expected: <200> but was: <400>`

Common pattern: **a perfectly valid HTTP/1.1 (or HTTP/2 handshake) request gets rejected with
`400 Bad Request` (or the connection is closed mid-handshake) when the reactor is under
multi-module test load**. In isolation (`mvn -pl chappe-cli test` or running the single test
5×) every test passes — failure rate ≈ 33% across the full reactor.

### Diagnostic so far
- Branch clean, HEAD `d8e0b51`, no local diff
- 5/5 isolated runs of `ServeCommandTest#servesIndexFromYamlConfig` → green
- 3/3 isolated runs of full `chappe-cli` test suite → green
- 5 full `./mvnw clean install` runs → 2 green, 3 red — **the failing test mutates every run**:
  - `ServeCommandTest.servesIndexFromYamlConfig` (400 vs 200)
  - `Http2GrpcTransportTest.unaryEcho` (EOFException at handshake)
  - `ExtensionSpiTest.requestUriHasAuthorityFromHostHeader` (400 vs 200)
  - `HttpMethodsTest.patchWithBody` (`HTTP/1.1 header parser received no bytes`)
  - `ExtensionSpiTest.staticFilePathTraversal` (**401 vs 403** — see below)
  - `Http2GrpcTransportTest.gzipRequestDecodedAutomatically` (`Broken pipe` mid-write)
- All failing tests use real socket I/O against a `port=0` server
- **Confirmed not related to a `:8080` port collision** — even with 8080 free, 3/3
  full reactor runs still flake on different tests

### Critical signal — `401` instead of `403` on a static-file test
`ExtensionSpiTest.staticFilePathTraversal` tests a path traversal attempt against a
**static-file server with no auth in scope**. The server simply cannot produce a `401
Unauthorized` from its own routes — there is no challenge, no realm. Yet the client
receives one. The only plausible source is a **cross-connection contamination**: the
client socket reads bytes that belong to a *different* `Server` instance running
elsewhere in the JVM (or a different test in the same fork) that legitimately answered
`401` for an auth-protected endpoint.

This pinpoints the cause to **JVM-wide shared mutable state**:
- A `static` `ByteBufferPool` whose recycled buffers leak bytes across `Server` instances;
- A `static` socket / `ServerSocketChannel` map keyed on something not unique per `Server`;
- A `static` `RequestContext` / `ScopedValue` carrier that bleeds across handlers when
  multiple servers run in parallel.

The 400-vs-200, EOF, Broken-pipe, "no bytes" symptoms all fit the same root cause:
the parser ingests bytes that belonged to a previous request (whether on the same
connection or on a sibling Server's pool), parses junk, and either rejects (400) or
closes mid-frame (EOF / Broken pipe).

### Cause hypothesis
Server-side race condition — likely candidates:
1. **`ByteBufferPool` corruption** under concurrent connection burst (a buffer is recycled
   while still being read by another thread).
2. **Parser state leak** — `Http11Parser` or HPACK decoder reuses state from a previous
   connection (no per-connection isolation).
3. **`RequestContext.CURRENT` ScopedValue leak** between virtual threads.

The fact that the symptom mutates between `400 Bad Request` and `EOFException` strongly
suggests the server reads garbage bytes (recycled buffer) and either fails the request-line
parse (→ 400) or closes mid-frame (→ EOF).

### Minimal repro
```bash
cd chappe
for i in 1 2 3 4 5; do ./mvnw -ntp clean install >/tmp/r$i.log 2>&1; \
   grep "Tests run.*Failures: [1-9]" /tmp/r$i.log | head -1; done
```
≈ 33-50% red rate on a quiet machine.

### Investigation results (this session)
- `ByteBufferPool` is a per-instance field of `ChappeServer` (not a static singleton),
  and its `ThreadLocal<ArrayDeque<ByteBuffer>>` is per-instance too → pool isolation OK.
- The 401 in `ExtensionSpiTest.staticFilePathTraversal` matches exactly the 401 that
  `RouterTest.filterBlocksUnauthenticated` produces on `/admin/dashboard`. Both tests
  live in `chappe-tests`, same surefire fork, no `<parallel>` configured → tests run
  sequentially. So the 401 must travel **across the `Server.stop()` / `Server.start()`
  boundary** within the same JVM fork.
- `ChappeServer.stop()` calls `executor.shutdownNow()` then `awaitTermination(graceMs)`.
  `shutdownNow()` only **interrupts** the running virtual threads — a VT blocked in
  `channel.write()` (response body) is *not* cancelled by interrupt; it finishes its
  write loop. If the grace period expires before the VT lands, the next test starts
  a new Server and the OS may recycle the freed port immediately (especially under
  `SO_REUSEADDR`). The leftover VT then writes its `401` bytes onto a socket that
  the *new* Server now serves to a *different* test's client.

### Fix v1 applied (partial — knocks down rate from ~60-70% to ~20-40%)
`ChappeServer` now:
1. Tracks every accepted `SocketChannel` in a `ConcurrentHashMap`-backed set
   (`activeConnections`).
2. `acceptLoop()` does the registration *immediately* after `accept()` and re-checks
   `running.get()` (plus catches `RejectedExecutionException`) to close any client
   that races against `stop()`.
3. `handleConnection()` de-registers in `finally` (regardless of how it exits).
4. `stop()` now force-closes every still-live `SocketChannel` *after* closing the
   `ServerSocketChannel` and joining the accept thread, but *before*
   `executor.shutdownNow()`. Closing the channel turns any in-flight `channel.write()`
   into `ClosedChannelException` (the only thing that actually unblocks a write —
   `Thread.interrupt()` does not).

### Remaining residual flake (~20-30% rate, different shape)
After the fix two new failure patterns appear:
1. `WebSocketRfc6455Test.serverDoesNotAcceptUnmaskedClientFrame` → handshake gets
   `HTTP/1.1 404 Not Found` (still cross-Server, but harder to trigger).
2. `ExtensionSpiTest.requestAttributes` → expected `user=admin`, got `` (empty body).
   This one is *intra*-Server: a single Server using keep-alive seems to leak
   `Request.attribute()` / `RequestContext` state between successive requests on
   the same connection (`Request#attribute` map not cleared between requests on a
   keep-alive socket, *or* `RequestContext.CURRENT` ScopedValue not re-bound).

### Next step (dedicated session)
1. Investigate `HttpConnection` (HTTP/1.1) keep-alive loop: confirm that
   `Request#attribute()` map and any `ScopedValue` carrier are reset on every
   new request, not reused across pipelined / keep-alive iterations.
2. Consider disabling `SO_REUSEPORT` on test profiles (`bindWithRetry()` calls
   `setReusePort`) — that option allows two `Server` instances to receive
   connections on the same port concurrently and is unsafe inside a single JVM
   where multiple servers come and go.
3. Add a `Connection: close` short-circuit when `stop()` is called: walk the
   live HTTP/1.1 connections and refuse further requests so keep-alive can't
   sneak in a late one.

### Next step
1. Reproduce in a microbenchmark: start/stop 100 servers in a row with concurrent
   requests in flight; observe whether late bytes appear on the next server's port.
2. In `ChappeServer.stop()`, wait for **all** in-flight `channel.write()` to drain
   before closing the serverChannel (block on a per-connection `latch`), or
   explicitly close all client `SocketChannel` instances first to fail their writes.
3. Verify `SO_REUSEADDR` setting on the `ServerSocketChannel` — if set, TIME_WAIT
   sockets can be reassigned immediately to a different `Server` instance in the
   same JVM.
4. Alternative quick win: add a brief sleep (50 ms) in `Server.stop()` between
   serverChannel close and executor termination to let pending writes flush.
5. Capture server-side bytes on the 400 path (`io.vidocq.chappe.http.Http11Parser`)
   to confirm the parser sees recycled bytes rather than a malformed real request.

---

## CHAPPE-003 — WebSocket handler exceptions were swallowed silently (no log)
- **Date**: 2026-06-01 — **Status**: FIXED
- **Severity**: medium (observability — turned any handler bug into a silent, hard-to-diagnose failure)
- **Surfaced by**: Arago LAB seat locking (cf. Arago `ARAGO-007`) — a repository call threw inside
  `onText`; the socket closed but nothing was logged, so the cause was invisible.

### Symptom
When a `WebSocketHandler` callback (`onOpen`/`onText`/`onBinary`) threw, `WebSocketConnection` closed
the connection (1011) but the throwable vanished: `safeError` only delegated to `handler.onError`,
whose default implementation is an empty no-op. A handler that does not override `onError` (the common
case) lost the exception entirely — no stack trace, no log.

### Cause
`WebSocketConnection.safeError(Throwable)` called `handler.onError(this, t)` and nothing else. The
`WebSocketHandler.onError` default is `{}`, so the framework relied on the application to surface its
own errors.

### Fix
`safeError` now logs through a `System.Logger` (JDK, zero-dep) before delegating: routine I/O drops and
client protocol violations (`IOException`, `WebSocketProtocolException`) at DEBUG, any other throwable
(a handler-side bug) at WARNING. The close behaviour is unchanged. Regression:
`WebSocketEchoTest.handlerErrorIsLoggedNotSwallowed` (captures `System.Logger` output deterministically
via a test `System.LoggerFinder`). Full reactor green incl. 53 RFC 6455 conformance tests.

## CHAPPE-002 — WebSocket routes did not expose route `{pathParams}` to the handshake
- **Date**: 2026-06-01 — **Status**: FIXED
- **Severity**: medium (any WS endpoint with a `{var}` in its pattern, e.g. `/ws/rooms/{pin}`)
- **Surfaced by**: Arago Phase 1 (room chat WebSocket) — `handshake.pathParams().get("pin")` was null.

### Symptom
`Router.webSocket("/ws/rooms/{pin}", handler)` matched the upgrade (the connection opened), but
`onOpen(ws, handshake)` received a `Request` whose `pathParams()` was empty — the `{pin}` capture
was lost. HTTP routes populate `pathParams()`; WS routes did not.

### Cause
`DefaultRouterBuilder.webSocket(...)` returns a `WebSocketUpgrade` from the route lambda. The lambda
received the param-wrapped `Request` (route matching wraps it via `withPathParams`), but
`WebSocketUpgrade` carried only the handler. `HttpConnection` then handed the **raw** request (no
captures) to `WebSocketConnection` → `onOpen`.

### Fix
`WebSocketUpgrade` now carries the matched handshake `Request`; the `webSocket` lambda passes the
param-wrapped `request` into it; `HttpConnection` prefers `upgrade.handshakeRequest()` over the raw
request when invoking the WS connection. Regression: `WebSocketEchoTest.pathParamsReachHandshake`.

## CHAPPE-001 — Truncated Responses on Large Files (SO_SNDBUF Saturated)

- **Date**: 2026-05-09
- **Status**: FIXED (commit in progress)
- **Severity**: critical (silent response corruption)

### Symptom

On `https://staging-doc.vidocq.dev/chappe-fr/index.html` (Antora behind openresty
which `proxy_pass`es to Chappe over cleartext HTTP/1.1), images load only
partially and the browser hangs waiting for the rest — the server has stopped
sending but advertised a full `Content-Length`, so the client waits
indefinitely.

### Minimal repro

```java
// Tests/LargeStaticFileTest.java
// 1. Serves an 8 MiB file through StaticFileHandler
// 2. Slow client-side drain (4 KiB chunks, 2 ms sleep)
// 3. Client SO_RCVBUF = 16 KiB to quickly saturate the server SO_SNDBUF
// → receives 319,020 / 8,388,608 bytes, then the server stops sending
```

On macOS Sonoma + Java 25, reproduction is systematic in ~250 ms.

### Cause

`HttpResponseWriter.writeBody()` line 261 (before patch):

```java
while (remaining > 0) {
    long transferred = fc.transferTo(position, remaining, channel);
    if (transferred <= 0) break;        // ← BUG
    position += transferred;
    remaining -= transferred;
}
```

`FileChannel.transferTo(SocketChannel)` can return **0** on a blocking
`SocketChannel` when the kernel `SO_SNDBUF` is saturated: the underlying
`sendfile(2)` handles this case with EAGAIN-like behavior on some platforms
(documented on macOS, Linux on some versions — see JDK-8264762, JDK-8230846).

The `break` on `transferred <= 0` confuses this transient return value with a
real EOF (`< 0`) and silently truncates the response.

### Fix

Distinguish EOF (`< 0`) from retry (`== 0`):

```java
if (transferred < 0) break;        // real EOF
if (transferred == 0) {
    Thread.yield();                // SO_SNDBUF saturated, retry
    continue;
}
position += transferred;
remaining -= transferred;
```

### Regression coverage

`chappe-tests/.../LargeStaticFileTest.java` — slow-drain 8 MiB test, verifies
that `Content-Length` is fully consumed and SHA-256 matches byte-for-byte.

### Related notes (to investigate separately)

- `Http2Connection.waitForSendWindow` — possible race: multiple concurrent
  streams read `connectionSendWindow.get()` in parallel and may exceed the
  advertised window. Not reproduced here (H2 path inactive on staging behind
  openresty), but should be fixed on the HTTP/2 side.

### Production validation (post-fix)

After deploying `8d670fb` (fix + X-Chappe-Build observability) on
staging-doc.vidocq.dev behind oauth2-proxy + NPM:

- 624 cumulative requests across the 7 PNG logos (877 KB → 2.4 MB)
- Profiles: 84-way parallel burst × 5 cycles, 200-random burst, slow drain
  `--limit-rate 200K`
- **0 failures, 0 timeouts, 0 truncations** (vs 9/21 = 43% failures pre-fix)

A pre-fix variant that was observed (timeout at ~96% of the body, suspected as
"2nd bug") was actually the same `transferTo==0` bug manifesting under a
different profile (late SO_SNDBUF saturation) — resolved by the same commit
`ef864e8`.

# BUG.md — foy

## BUG-20261230-60 — `isOpen()` was false before `onClose` ran, and the path parameters had no order

- Date: 2026-12-30.
- Module: `foy-websocket`.
- Symptom: with the jars of the Eclipse bundle, 67 more tests of the WebSocket TCK run; 10 failed. Nine `close*Test` read
  what `onClose` did once `Session.isOpen()` is `false`, and `onClose` had not run. `getPathParametersTest` reads the path
  parameters in the order of the path.
- Repro: `FoySessionTest.aSessionThatClosesIsOpenUntilOnCloseReturns`,
  `EndpointRegistryTest.thePathParametersAreInTheOrderOfThePath`.
- Cause: `isOpen()` was `false` as soon as a Close frame went out or came in, where its Javadoc says "if and only if the
  underlying socket is open"; `Map.copyOf` gives another order in each JVM.
- Found with it: the `onClose` of a programmatic `Endpoint` that threw did not reach its `onError` (`close12Test`,
  `FoySessionTest.anOnCloseThatFailsReachesOnErrorOnce`); an annotated endpoint's did.
- Status: FIXED on `feat/websocket-tck`. A failed `onClose` calls `onError`. The session is open until `onClose` returns; the parameters keep their order.

## BUG-20261229-62 — An unknown `@PathParam` of type `Boolean` gave `null`, and two tests of the WebSocket TCK count on `false`

- Date: 2026-12-29.
- Module: `foy-websocket`.
- Symptom: `booleanToBooleanWithPathParamTest` and `stringToBooleanTest` of the `websocketmessage` package failed at their
  last request, `/fullbooleansessionpathparam/false`, with a `NullPointerException` in the endpoint of the TCK.
- Repro: `AnnotatedEndpointEndToEndTest.anUnknownPathParameterIsFalseForABooleanAndNullForTheOthers`.
- Cause: `WSFullBooleanAndSessionAndPathParamServer` declares `@PathParam("{param}") Boolean`, with the braces, which names
  no variable of the path. The Javadoc of `PathParam.value()` says `null`; section 4.3 says it for a `String` parameter,
  and builds a boxed value as the constructor of a `String` does, which gives `false`. Tyrus and Tomcat convert the `null`
  with `Boolean.valueOf`, and pass because the segment of the test is `false` too.
- Status: FIXED on `feat/websocket-tck`: an unknown name gives `false` to a `Boolean`, `null` to the other types. The
  braces are not accepted as a name. The tests assert nothing about path parameters; a report to the TCK is optional.

## BUG-20261229-61 — A WebSocket message in parts was gathered in memory, both ways

- Date: 2026-12-29.
- Module: `foy-websocket`, `foy-core`, `foy-api`, and Chappe's `chappe-websocket`.
- Symptom: `RemoteEndpoint.Basic.sendText(String, boolean)` and `sendBinary(ByteBuffer, boolean)` sent nothing before the
  last part, and a `MessageHandler.Partial` got a fragmented message as one part. 19 tests of the WebSocket TCK failed.
- Repro: `AnnotatedEndpointEndToEndTest.aMethodOfThePartsGetsEachFrame`, `WebSocketTakeoverPartsTest`, `SendTurnTest`,
  and Chappe's `WebSocketMessagePartsTest`.
- Cause: a choice of lot 1 (`WEBSOCKET.md` section 6): Chappe gave and took whole messages only.
- Status: FIXED on `feat/websocket-tck`. Chappe gives the frames to a handler that asks for them and sends a message in
  parts; Foy carries both. No message of another thread goes between two parts (`SendTurn`).

## BUG-20261229-60 — What the WebSocket TCK found in the endpoints and the handshake

- Date: 2026-12-29.
- Module: `foy-websocket`, `foy-core`.
- Symptom, each with its test:
  - an endpoint refused while the application starts left the others deployed (section 5.2.1):
    `EndpointDeploymentEndToEndTest`;
  - a configuration that names an annotated class was refused by `addEndpoint` and `upgradeHttpToWebSocket`: same class;
  - `onClose` heard 1006 for a message over the maximum, where the peer read 1009: `SessionEndToEndTest`;
  - `HandshakeRequest.getParameterMap` left out the variables of the path: `HandshakeRequestImplTest`;
  - the user properties counted the two addresses Foy answers among the application's: `FoySessionTest`;
  - the default configurator ignored the extensions of the endpoint: `DefaultConfiguratorTest`;
  - a `char` parameter refused a text longer than one character: `TextValuesTest`;
  - `connectToServer` threw an `IOException`, not a `DeploymentException`, for a server that answers with another status
    than 101: `ClientEndToEndTest.aRefusalIsADeploymentException`.
- Cause: points where the TCK is stricter than, or differs from, the reading of the specification made in lots 1 to 3.
- Status: FIXED on `feat/websocket-tck`.

## BUG-20261227-01 — Two servlets on one url-pattern are accepted when an annotation declares one of them

- Date: 2026-12-27.
- Module: `foy-core` (`DescriptorMerger`).
- Symptom: section 12.2 forbids mapping one url-pattern to two servlets. Two `@WebServlet`s on `/x`, or a servlet of
  `web.xml` and a `@WebServlet` of another name on `/x`, were deployed; one of the two served the pattern.
- Repro: `DescriptorMergerTest.patternOnTwoAnnotatedServletsFails` and `patternOnAWebXmlServletAndAnAnnotatedOneFails`.
- Cause: `ComponentMerger` compares the descriptors only; nothing compared the annotated servlets with each other or
  with the descriptors. Found while fixing BUG-20261211-24.
- Status: FIXED on `fix/foy-servlet-leftovers-3`. `DescriptorMerger` checks the merged servlets and fails the
  deployment with a `ServletException` that names the pattern and both servlets. A pattern the application's `web.xml`
  moves away from an annotated servlet (a `<servlet-mapping>` for its name) is no conflict.

## BUG-20261226-91 — the container flushed the writer a forward had closed

- **Date**: 2026-12-26
- **Symptom**: after a `RequestDispatcher.forward`, `getWriter().checkError()` returned `true` although nothing was lost, and every forwarded request built and swallowed an `IOException: Stream closed` inside `PrintWriter.flush`. Seen in the flight recordings of a servlet forwarding to a JSP page: 5 807 of the 5 867 recorded throw events.
- **Repro**: `ServletDispatcherEndToEndTest#anOrdinaryForwardNeverFlushesTheWriterItClosed`, `HttpServletResponseImplTest#theContainersDrainsLeaveAClosedWriterAlone`.
- **Cause**: the forward closes the writer, then the container drains it again (`closeAfterForward`, and `finishBody` for a live body) through `HttpServletResponseImpl.drainWriter`, which flushed it whether closed or not.
- **Data loss**: none from this defect. Every write drains the encoder into the output stream, so a closed writer holds nothing. A write of the application after the close is discarded as before and reported by `checkError()`; before the fix that report could not be told apart from the false one after any forward.
- **Fix**: the writer remembers it was closed, and the container's drain leaves it alone. The application's own `flush()` after `close()` is unchanged.
- **Status**: FIXED (foy-closed-writer-flush).

## BUG-20261226-90 — every servlet request resolved `RequestContextController` again
- **Date**: 2026-12-26
- **Symptom**: under load Vidocq used 49 % more CPU than Tomcat on a servlet writing four bytes (BENCH-20261225-04 of `Vidocq/vidocq-benchmarks`). In the flight recordings of that run, 44 to 46 % of the Java CPU samples and 48 to 49 % of the sampled allocation on `GET /ping` at 80 000 req/s (three passes) went through `CdiRequestScopeListener.requestInitialized`; on a JSP page at 30 000 req/s, 14 % and 10 %.
- **Repro**: `CdiRequestScopeListenerTest#theBeanIsResolvedOnceAndEachRequestHasItsOwnController` (3 requests, 3 lookups before the fix).
- **Cause**: the listener did `beanManager.createInstance().select(RequestContextController.class)`, `isResolvable()` and `get()` on every request, so the container ran two typesafe resolutions per request. Vauban does not cache the resolution of an `Instance` lookup (`InstanceImpl` calls `getBeans` each time), which belongs to Vauban and is not changed here.
- **Fix**: the bean is resolved once; each request still gets its own `@Dependent` controller, through `getReference`.
- **Status**: FIXED (foy-request-controller-lookup, Vidocq/vidocq#1440).

## BUG-20261225-60 — `writerPrintWhenNotReadyThrowsIseAndSendsNothing` hung 30 s when the client read as fast as the servlet wrote
- **Date**: 2026-12-25
- **Symptom**: `ServletNonBlockingIoEndToEndTest.writerPrintWhenNotReadyThrowsIseAndSendsNothing` failed in the `producer` job of #1409 (no Foy change) with `SocketTimeoutException: Read timed out` after 30.05 s (`Client.readAll`, line 545), with `async timeout after the response was committed; connection aborted` logged by `ChappeServletBridge` at the same second. 67 ms and green locally, also with every core busy.
- **Repro**: lower the test's write cap from 4096 blocks to 1: the loop stops on the cap while `isReady()` is still `true`, the `"!"` is accepted, nothing completes the async context, and the test fails with the same error after 30.09 s.
- **Cause**: the test, not Foy. The client read the response while the servlet wrote it, so a client that drains as fast as the servlet writes keeps the pipe from filling: `isReady()` never answers `false` and the loop stops on its 16 MiB cap. The cap was meant to fail the test, but after it nothing called `complete()`, so the request waited for the 30 s async timeout. Foy itself was checked: `ResponsePipe.onCapacity` runs the callback at once when the pipe already has room, so a false `isReady()` cannot lose its `onWritePossible`.
- **Fix**: the client reads nothing until the servlet has met a false `isReady()` (a latch), so the pipe and the socket buffers fill; the cap is 64 MiB and, if reached, ends the response so that the assertion names the number of blocks written. With the cap at 1 the test now fails in 77 ms on that assertion; green 11 runs out of 11, the class 11/11.
- **Status**: FIXED (fix/foy-nio-writer-hang).

## BUG-20261222-65 — `multipart/form-data`: what follows the close delimiter counted in `maxRequestSize` only by chance
- **Date**: 2026-12-23
- **Symptom**: a body whose epilogue takes it past `maxRequestSize` was refused when the epilogue arrived with the close delimiter, and accepted when it arrived later.
- **Repro**: `MultipartParserTest#theEpilogueCountsInTheRequestSize`.
- **Cause**: `MultipartParser.parse` stopped reading at the close delimiter.
- **Status**: FIXED (test/foy-fuzz).

## BUG-20261222-66 — `multipart/form-data`: an encoded `filename*` kept control characters
- **Date**: 2026-12-23
- **Symptom**: `filename*=UTF-8''a%0D%0A%00b` gave a submitted file name holding CR, LF and NUL, which the plain `filename` form refuses.
- **Repro**: `MultipartParserTest#anEncodedFileNameWithAControlCharacterIsIgnored`.
- **Cause**: the check of control characters ran on the header text, before percent-decoding.
- **Status**: FIXED (test/foy-fuzz): such a `filename*` is ignored, like any other invalid one.

## Programmatic WebSocket endpoints had no generated companion (cross-reference: BUG-20261223-40)

- Date: 2026-12-23.
- Entry: `vidocq-runtime/BUG.md`, BUG-20261223-40, where the runtime found it (Vidocq/vidocq#1241); the cause lay here.
- Module: `foy-processor` (`ComponentModel.kind`), seen through `foy-core` (`WebComponentRegistry`).
- Symptom: an `Endpoint` subclass an application registers with `ServerEndpointConfig.Builder.create(...)` needed
  `opens <package> to io.vidocq.foy.core` on the module path; without it every handshake on its path answered `500`.
- Repro: `ProgrammaticEndpointModuleTest` (`foy-websocket`), and
  `ComponentKindsGenerationTest.programmaticWebSocketEndpoint` (`foy-processor`).
- Cause: the processor generated companions for servlets, filters, listeners and initializers only; the registry then
  used the Class-File tier, whose hidden class needs the package open, and reflection.
- Fix: a concrete `jakarta.websocket.Endpoint` subclass gets a `PLAIN` companion and its services line; documented in
  the usage, integration, reference and migration pages.
- Status: Fixed.

## BUG-20261221-45 — A TRACE request reached the servlets, whose default `doTrace` echoes the request headers

- Date: 2026-12-21.
- Module: `foy-core` (`ChappeServletBridge.handle`, `HttpServletResponseImpl`).
- Symptom: a `TRACE` request on any path an application servlet maps reached its `service`, with no check and no
  option to turn it off. The default `doTrace` of an `HttpServlet` answers `message/http` with the request line and
  every header it received, the `Cookie` and `Authorization` headers included, so a client could read back the
  credentials a browser or a proxy added to its request. `HttpServlet.doOptions` also listed `TRACE` in `Allow`.
- Repro: `TraceMethodEndToEndTest` (`foy-core`): `TRACE /ctx/plain` with a session cookie and a BASIC
  `Authorization` header answered `200` from the servlet; `OPTIONS /ctx/plain` answered `Allow: GET, HEAD, TRACE,
  OPTIONS`.
- Cause: the bridge dispatched every method to the application; only the container default servlet refused
  `TRACE`.
- Fix: the bridge answers `TRACE` with a plain `405` and `Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS`, before any
  listener, filter, servlet or error page, unless the context parameter `io.vidocq.foy.allowTrace` is `true` (`true`
  or `false`, ignoring case; another value stops the deployment). While it is refused, an `Allow` header the
  application sets loses its `TRACE` entries; when allowed, `OPTIONS *` lists `TRACE`. Documented in the
  configuration page (`trace-explained`), the usage and migration pages.
- Status: Fixed.

## BUG-20261221-44 — The session id was read from and written into URLs by default

- Date: 2026-12-21.
- Module: `foy-core` (`VidocqServletContext.getDefaultSessionTrackingModes`).
- Symptom: an application that sets neither `<tracking-mode>` nor `setSessionTrackingModes` had the tracking modes
  `COOKIE` and `URL`. A request with no session cookie and a `;jsessionid=<id>` path parameter reached the live session
  `<id>`, and `encodeURL` / `encodeRedirectURL` appended `;jsessionid=<id>` to the URLs of every first response. A
  session id in a URL lands in access logs, browser history, `Referer` headers and shared links, where anyone who
  reads it holds the session: a second credential channel that a browser holding cookies never needs.
- Repro: `SessionCoreTest.defaultModesIgnoreAUrlSessionId` and `defaultModesNeverRewriteUrls` (`foy-core`): create a
  session, then `GET /ctx/s/peek;jsessionid=<id>` without the cookie found it; `encodeURL("page?x=1#f")` gave
  `page;jsessionid=<id>?x=1#f`.
- Cause: the default modes followed Tomcat (BUG-20261009-07's ruling), `{COOKIE, URL}`. The specification leaves the
  default modes to the container.
- Fix: the default is `COOKIE` alone. Each source of the id was already read only when its mode is effective, so a
  `;jsessionid=` no longer finds a session and `encodeURL` adds nothing. An application that serves clients without
  cookies asks for `COOKIE` and `URL` with `<tracking-mode>` or `setSessionTrackingModes`. Documented in the migration
  page (`url-tracking-off`), the reference and the configuration page.
- Status: Fixed.

## BUG-20261220-04 — The container's own locks were the session, the async context and the servlet context the application holds

- Date: 2026-12-20.
- Module: `foy-core` (`HttpSessionImpl`, `AsyncContextImpl`, `VidocqServletContext`, `SessionManager`),
  `foy-cdi-vauban` (`HttpSessionStore`).
- Symptom: a `synchronized (session)` block of the application, or of a CDI container, stalled the container itself. Vauban
  takes one around the creation of every `@SessionScoped` bean (its constructor, producers, `@PostConstruct` and
  interceptors run inside it), so a slow bean held the monitor that every other request of that session needs to
  begin and end its access, that the single session-reaper thread needs to expire sessions (and so every session it
  had not reached yet), and that the search for the least recently used session takes on every session. The same held
  for `synchronized (asyncContext)` (`complete()`, `dispatch()`, `fail()` and the end of the cycle) and for
  `synchronized (servletContext)`. It also turned a lock order of the container into a deadlock: the bound on the
  sessions per caller (`maxSessionsPerPrincipal`, 10 by default) takes the login index lock and then the monitor of
  each session it ends, while a thread that holds a session monitor and then invalidates the session, logs out or
  logs in takes the login index lock: each waits for what the other holds.
- Repro: `ApplicationMonitorTest`, `AsyncContextMonitorTest`, `ServletContextMonitorTest` (`foy-core`): the container's
  work on an object whose monitor another thread holds never returned (a request of the session, the expiry pass, a
  creation at the session limit, an id change, `complete()`, `dispatch()`, the lazy component factory); the login that
  ends the oldest session and the invalidation or logout of that session by the application deadlocked.
  `SessionMutexTest` (`foy-cdi-vauban`): a session-scoped bean whose creation waits stalled the other requests of its
  session.
- Cause: `HttpSessionImpl`, `AsyncContextImpl` and `VidocqServletContext` used `this` as their monitor, and the
  application receives those very objects (`request.getSession()`, `getAsyncContext()`, `getServletContext()`: they are
  not wrapped). `HttpSessionStore.mutex()` returned the session itself, so Vauban's creation work ran under the
  container's monitor.
- Fix: each class keeps its state under a private monitor, never reachable by the application (`SessionManager`'s id
  change takes the session's through `HttpSessionImpl.underMonitor`). The login index lock and a session's monitor are
  now taken in one order only, inside the container: the lock first. `HttpSessionStore.mutex()`, the lock Vauban takes
  around the creation of a session-scoped bean, is an object private to the session (`SessionMutex`, implemented by
  `HttpSessionImpl`), neither the session nor an attribute nor a note, so it is never exported.
- Status: Fixed.

## BUG-20261219-49 — A logout between the WebSocket handshake and `onOpen` leaves the WebSocket open with its principal

- Date: 2026-12-19.
- Module: `foy-websocket` (`FoyServerContainer`, `FoySession`).
- Symptom: `HttpServletRequest.logout()` without an invalidation, on a request of the HTTP session that
  authenticated a WebSocket handshake, closed nothing when it ran after the handshake built its WebSocket session
  and before `onOpen`: the WebSocket opened, `Session.getUserPrincipal()` answered the user who logged out, and the
  keep-alive pings held it open for as long as the peer answered them. The window covers the end of the servlet
  chain, the write of the 101 and the drain of an unread request body; a peer that reads slowly widens it. A login as
  another caller on that session, which logs the previous one out first, was missed the same way.
- Repro: `HttpSessionWatchTest.aLogoutBetweenTheHandshakeAndTheOpenClosesTheSession` and
  `aLogoutThenAnIdChangeBeforeTheOpenStillClosesTheSession` (`foy-websocket`): no Close frame came, and the principal
  was still there.
- Cause: the handshake read the principal on the request thread, and the watch of the HTTP session registered only
  in `onOpen`. A logout in between found no WebSocket to close, and `opened` then checked that the HTTP session had
  not ended, never that it had not logged out: a logout leaves no trace as an end does in `ending`.
- Fix: `FoyServerContainer` counts the logouts of each live HTTP session, by its current id (moved on an id change,
  dropped when the session ends). A WebSocket session reads that count when the handshake builds it; `opened`, once
  the watch is registered, ends it as a logout (1008 `the user logged out`, `getUserPrincipal()` answers `null`)
  when the count grew since. The logout counts before it looks for the WebSockets to close, so a logout concurrent
  with the registration is caught by one side or the other. A logout before the handshake, followed by a login
  again, leaves the WebSocket open (`aLogoutBeforeTheHandshakeOrOfAnotherHttpSessionLeavesTheSessionOpen`).
- Status: Fixed. Still open: a logout that runs while the handshake request is between its authentication and the
  build of its WebSocket session (the filters, the configurator, the endpoint instance) is not seen, as the request
  keeps the identity it bound at its start.
## BUG-20261219-48 — WebSocket: the asynchronous send queues are bounded per session only, not for the container

- Date: 2026-12-19.
- Module: `foy-websocket` (`AsyncRemote`, `SendBudget`, `SessionLimits`, `FoyServerContainer`).
- Symptom: the bound of BUG-20261210-12 (10,000 sends and 16 MiB waiting behind the one being written) applied to
  each session alone. An endpoint that pushes payloads distinct per session through `getAsyncRemote()` (an echo, a
  per-user feed) let a client open many sessions and read none of them: each queue filled up to just under 16 MiB,
  and with Chappe's default of 1,000 connections per address one host could hold about 16 GiB of queued payloads,
  enough to exhaust the heap of every application in the JVM.
- Repro: `AsyncSendBudgetTest`: with a container bound of 20 bytes, a session holding 15 bytes and another holding
  3, a send of 4 more bytes on the second one was accepted and nothing closed.
- Cause: `AsyncRemote.fits` checked only the counters of its own session; nothing counted the bytes that wait across
  the sessions of the container.
- Fix: a `SendBudget`, one per `FoyServerContainer`, counts the bytes every waiting send holds. When a send takes
  them beyond `SessionLimits.maxTotalQueuedBytes` (default 256 MiB, context parameter
  `io.vidocq.foy.websocket.max-total-queued-bytes`, `0` or less for no limit), the open session that holds the most
  is shed, the heaviest first, while they stay beyond: its waiting sends fail with an `IOException` and it closes
  with 1001 `send queue full` (`onClose`: 1006), as at its own bound. When no other session holds more than the
  sender, the sender's session is the one that closes, its send failing with it. A send is still accepted when
  nothing waits in its session, whatever its size.
- Behaviour change: an application whose sessions together keep more than 256 MiB waiting now sees the heaviest of
  them closed; it raises or lifts the bound with the context parameter.
- Not covered: the weight of a text is still one byte per character (a non-Latin-1 `String` takes two on the heap),
  and neither the send being written nor its encoded copy is counted.
- Status: Fixed.

## BUG-20261219-24 — `@ServletSecurity` is ignored on a servlet that is an enum or a record

- Date: 2026-12-19.
- Module: `foy-core` (`ClassFileDescriptorReader`).
- Symptom: a servlet whose class is an enum or a record (so with no `@WebServlet`), annotated with
  `@ServletSecurity` and registered from `web.xml` or with `ServletContext.addServlet`, was deployed with no
  constraint and no message: its URLs answered without credentials. The same annotation on a class whose bytes
  cannot be read was applied.
- Repro: `ClassFileDescriptorReaderTest.servletSecurityOfAnEnumOrRecordServletIsRead`.
- Cause: the reader decided whether a class is a component and whether its `@ServletSecurity` applies in one step;
  an enum or a record is no plain class, so it returned no descriptor before reading the annotation.
- Fix: for a servlet that is no component, the reader still returns a plain descriptor holding the
  `@ServletSecurity` it declares or inherits, as it does for a class whose bytes cannot be read.
- Status: Fixed. The build-time record is not changed: such a class gets no companion, and the runtime reader reads it.

## BUG-20261219-23 — `encodeURL` of a query-only URL copies the request's last path segment as the client wrote it

- Date: 2026-12-19.
- Module: `foy-core` (`HttpServletResponseImpl`, `RequestPaths`).
- Symptom: `encodeURL("?page=2")` returned the last segment of the raw request URI, then `;jsessionid=<id>`, then
  the query. The segment is free under a prefix or default mapping and Foy lets a quote, parentheses and a few
  other characters through, so a page that writes the result into a quoted string (`var next='...'`) was handed the
  client's own text. The only change made was a `./` prefix for a segment holding a colon.
- Repro: `SessionCoreTest.encodeUrlOfAQueryAloneWritesTheRequestsLastSegmentEncoded` (a request to
  `/ctx/s/x'-alert(1)-'` returned `x'-alert(1)-';jsessionid=...?a=b`), `RequestPathsTest`.
- Cause: `lastSegmentOfTheRequest` cut the raw request URI instead of resolving the URL against the request path as
  Foy reads it.
- Fix: the URL is resolved against the decoded request path (`RequestPaths.canonicalize`), and its last segment is
  written again by `RequestPaths.encodeSegment`: every character outside the RFC 3986 unreserved set is
  percent-encoded as UTF-8. A colon is then `%3A`, which makes the `./` prefix needless. A path that is refused, or
  an empty last segment, still leaves the URL unchanged.
- Behaviour change: `x:y` is returned as `x%3Ay;jsessionid=...`; a browser follows it to the same path.
- Status: Fixed.

## BUG-20261219-22 — The plain 500 logs the exception with the control characters of its message as they are

- Date: 2026-12-19.
- Module: `foy-core` (`ChappeServletBridge`, `LoggedFailure`).
- Symptom: when an exception left the application and no error page matched, the `ERROR` record carried the
  exception itself. A log formatter prints its message and those of its causes as they are, so a message quoting a
  decoded request value (`Integer.parseInt` of a parameter holding `%0D%0A`, an unknown enum constant) wrote a
  carriage return, a line feed or an escape character into the log: a line the client composed could pass for a
  record of its own.
- Repro: `WebAppDeployerEndToEndTest.aFailureLoggedByThePlain500HoldsNoRawControlCharacter` and
  `LoggedFailureTest`: a servlet throwing `IllegalArgumentException("bad id: " + id)` for `id=1%0D%0A[INFO ] forged`.
- Cause: the exception was handed to the logger unchanged, while the `UnavailableException` line of the same class
  already escaped its message.
- Fix: the record carries a `LoggedFailure`, a copy of the exception with the same stack, causes and suppressed
  exceptions, whose message goes through `ControlCharacters.escape`: each control character, and each backslash,
  is written as a Java Unicode escape. The other places of the bridge that log a failure are unchanged.
- Status: Fixed.

## BUG-20261219-21 — A refused WebSocket handshake writes the whole request path and Origin to the log, every time

- Date: 2026-12-19.
- Module: `foy-websocket` (`FoyServerContainer`), `foy-api` (`WarningLimiter`, moved from `foy-core`).
- Symptom: each handshake refused for its Origin logged one `WARNING` holding the request path and the Origin in
  full, each non-ASCII character written as six. A client repeating such requests on one connection made the log
  grow several times faster than its own traffic.
- Repro: `HandshakeEndToEndTest.aRefusalLogsAtMostAFixedPrefixOfTheOriginAndOfThePath` (an Origin of 4000
  non-ASCII characters gave a line of 4211 characters) and
  `repeatedRefusalsLogOneWarningAndTheRestAtDebug` (three refusals gave three warnings).
- Cause: `refuseOrigin` logged both values with no length limit and no rationing.
- Fix: the path and the Origin are cut at 128 characters in the line, and the line is a `WARNING` once a minute at
  most, the others at `DEBUG`, with the count of the ones held back on the next warning: the `WarningLimiter` that
  already rations the `UnavailableException` line, now in `foy-api` (package `io.vidocq.foy.spi.log`).
- Status: Fixed.

## BUG-20261219-46 — Many short header lines in multipart parts keep many times the body size on the heap

- Date: 2026-12-19.
- Module: `foy-core` (`MultipartParser`, `RequestLimits`), `foy-chappe` (`FoyChappeBoot.Builder`), Vidocq's
  `vidocq-runtime-foy-servlet-extension` (`ServletRequestLimits`).
- Symptom: the multipart parser bounded the parts of a body (`maxMultipartParts`, 50) and the bytes of the header
  section of a part (`maxMultipartPartHeaderSize`, 8 KiB), not its lines. Within those bounds a part could carry about
  1,600 header lines of 5 bytes (`ab:` and CRLF), kept in the part as a `Header` and a string per line, and a map
  entry per distinct name: about 400 KiB on the wire held several MiB on the heap, for as long as the client took to send the rest of the body,
  on any servlet with a multipart configuration that calls `getParts()`, `getPart()` or `getParameter*`.
- Repro: `MultipartParserTest.manyShortPartHeaderLinesAreRefusedByDefault` (`foy-core`): with the default limits, a
  part of a `Content-Disposition` and 1,600 `ab:` lines (under 8 KiB) parsed without error.
- Cause: `MultipartParser.readHeaders` kept every header line until the byte bound of the section; nothing counted
  them.
- Fix: a part holds at most 16 header lines by default, its `Content-Disposition` included (the bound Cassini's
  multipart reader uses); one more fails the parse with `MultipartLimitException` before the line is kept, so
  `getParts()` throws `IllegalStateException` and an uncaught one answers `413`, as the other multipart limits do.
  New container limit `RequestLimits.maxMultipartPartHeaders` (`-1` lifts it, `0` is refused), set by
  `FoyChappeBoot.Builder.maxMultipartPartHeaders(int)` and, on Vidocq, by the key
  `vidocq.servlet.max-multipart-part-headers` (`FoyExtensionTest.theHeaderLinesOfAPartComeFromTheConfiguration`);
  the seven-limit `RequestLimits` constructor keeps the default.
- Behaviour change: a part of more than 16 header lines, which parsed before, is refused.
- Status: Fixed.

## BUG-20261219-47 — WebSocket: the same-origin check left the scheme aside unless asked

- Date: 2026-12-19.
- Module: `foy-websocket` (`OriginPolicy`, `HandshakeScope`, `WebSocketInitializer`, `FoyServerContainer`),
  `chappe-api` (`WebSocketOrigins`, `DefaultRouterBuilder`), and the Vidocq runtime
  (`vidocq-runtime-foy-websocket-extension`, `vidocq-runtime-chappe-webserver-extension`).
- Symptom: out of the box, a TLS server accepted a WebSocket handshake whose `Origin` is the `http://` origin of its
  own host (`Host: app.example.com`, `Origin: http://app.example.com`), on a Jakarta endpoint as on a native route of
  the Vidocq runtime. A page served over plain HTTP from that host, which anyone on the network path can rewrite,
  then opened an authenticated `wss://` WebSocket with the user's cookies. The check that refuses it
  (BUG-20261214-28) was off unless `io.vidocq.foy.websocket.require-same-scheme` or
  `vidocq.websocket.require-same-scheme` was `true`: the same origin was the same host and port only.
- Repro: a Foy server with no init parameter answers `101` to `Origin: https://127.0.0.1:<port>` on a cleartext
  connection (`HandshakeEndToEndTest.theServerOriginOnAnotherSchemeIsRefusedByDefault`); the runtime behind a
  trusted proxy (`Forwarded: proto=https;host=shop.example`) answers `101` to `Origin: http://shop.example`, on Foy
  and on a native route (`FoyWebSocketForwardedTest.anHttpPageOfTheProxiedHttpsSiteIsRefusedByDefault`,
  `ChappeServerEndToEndTest.nativeRoutesCompareTheSchemeOfTheServerOriginByDefault`).
- Cause: `OriginPolicy.sameSchemeRequired` read an absent or blank parameter as `false`, and the runtime's
  `AllowedOriginsParameter.sameSchemeRequired` and `ChappeServerBootstrap` read an absent key as `false`, a choice
  made so that a TLS-terminating proxy nobody declared as trusted kept working.
- Fix: the same origin is the same scheme, host and port by default. An absent or blank
  `io.vidocq.foy.websocket.require-same-scheme` is `true`; `false` turns the scheme check off. The runtime key
  `vidocq.websocket.require-same-scheme` defaults to `true` (`config-user-keys.properties` of both extensions,
  `Hsts.flag(config, key, absent)`), sets the Foy parameter when given and applies
  `WebSocketOrigins.requireSameScheme(key)` to the native routes otherwise; the startup report shows
  `same scheme required  yes`. A `Host` without a port stands for the default port of the connection's scheme, as
  under the option before. A handshake refused for its scheme alone (the server's host and port on the other scheme:
  `OriginPolicy.refusesOnlyForTheScheme`, `WebSocketOrigins.refusesOnlyForTheScheme`) has a WARNING that says so
  and ends with `<setting>=false compares host and port only`: the init parameter, or the setting named by the new
  `io.vidocq.foy.websocket.require-same-scheme.setting-name`, which the runtime sets to its key. Foy gives that
  hint only when the container's own `checkOrigin` refused (the default configurator, or the API's base one, which
  delegates to it): an application configurator that refuses gets the plain WARNING. Chappe gains
  `WebSocketOrigins.requireSameScheme(String setting)`, whose WARNING ends the same way (without a setting:
  `a policy without WebSocketOrigins.requireSameScheme() compares host and port only`). Both lines keep
  their rationing and length cap (BUG-20261219-21 here, Chappe BUG-20261219-11: the hint is passed to
  `WebSocketRefusalLog.refused` as the policy's detail). A router built with Chappe's own API keeps `sameOrigin()` without the scheme, as
  before; `OriginPolicy.parse` alone also leaves it aside, `WebSocketInitializer` adds it.
- Behaviour change: a page of the server's host on the other scheme than the connection is refused (`403`). Behind a
  proxy that ends TLS and forwards over plain HTTP, every browser handshake is refused unless the proxy is trusted
  (`vidocq.http.proxy.trusted`, which makes the forwarded `https` request secure) or the scheme check is turned off
  (`vidocq.websocket.require-same-scheme=false`, `io.vidocq.foy.websocket.require-same-scheme=false`).
- Tests: `OriginPolicyTest` (`theSameSchemeParameterIsOnUnlessFalse`, `theSameSchemeParameterFalseTurnsTheOptionOff`,
  `aRefusalForTheSchemeIsTheServerOriginOnTheOtherScheme`, `theSchemeSwitchIsTheParameterUnlessTheRuntimeNamesItsKey`,
  `theDeployedDefaultComparesTheScheme`: `[::1]:8443` and `a:443`; `theSchemeIsIgnoredByDefault` of
  BUG-20261214-28 is now `parseAloneLeavesTheSchemeAside`),
  `HandshakeEndToEndTest` (`theServerOriginOnAnotherSchemeIsRefusedByDefault`,
  `aPortlessHostIsTheDefaultPortOfTheConnectionsScheme`, `theSameSchemeParameterFalseLetsTheServerOriginOnAnotherSchemeOpen`,
  `theSchemeRefusalNamesTheSettingTheRuntimeReports`, `anApplicationRefusalGetsNoSchemeHint`), `WebSocketOriginsTest`
  and `WebSocketOriginTest` (Chappe: the scheme setting, IPv6 and explicit default ports, the WARNING), `FoyWebSocketExtensionTest`, `ChappeServerEndToEndTest`
  (`nativeRoutesCompareTheSchemeOfTheServerOriginByDefault`, `theSameSchemeKeyFalseComparesHostAndPortOnly`,
  `theSchemeATrustedProxyForwardsIsComparedByDefault`), `FoyWebSocketForwardedTest`
  (`anHttpPageOfTheProxiedHttpsSiteIsRefusedByDefault`, `theSameSchemeKeyFalseLetsAnHttpPageOfTheProxiedHttpsSiteOpen`).
- Status: Fixed.
## BUG-20261219-45 — The default servlet sends page sources: a `*.jspf` fragment, and every page behind a servlet named `jsp`

- Date: 2026-12-19.
- Module: `foy-core` (`DefaultServlet`, `WebAppDeployer`).
- Symptom: the container default servlet sent a page source as text in two cases that BUG-20261210-115 and
  BUG-20261210-157 left open. A fragment kept outside `WEB-INF`, `/includes/header.jspf` say, is mapped by no servlet
  unless a `jsp-property-group` names `*.jspf`: with or without a page engine, a GET answered `200` with its source.
  And an application servlet named `jsp` (declared, annotated, disabled, or a `<jsp-file>` one) keeps the page
  engine's `jsp` servlet from being registered, while the no-engine stand-in is mapped only without an engine:
  nothing served `*.jsp`, `*.jspx` or the `jsp-property-group` patterns, and the default servlet sent every page as
  its source (`/admin.jsp` → `200`, scriptlets included), and nothing said why.
- Repro: `PageSourceNeverServedTest` (`foy-core`):
  `aServletNamedJspDoesNotLetTheDefaultServletSendThePages` (engine, servlet `jsp` on `/home`, property group
  `/pages/*` and `*.tpl`: `/admin.jsp`, `/doc.jspx`, `/pages/report.html`, `/layout.tpl` answered `200` with the
  source), `aFragmentIsNeverSentAsItsSourceWithAnEngine` and `aFragmentIsNeverSentAsItsSourceWithoutEngineNorJspConfig`
  (`/includes/header.jspf` → `200` with the source), `aNamedDispatchKeepsTheClientsPathAndIsRefused` (a servlet on
  `/assets/*` that hands requests to `getNamedDispatcher("foy.default")`: `/assets/header.jspf` → `200` with the
  source), `anAsyncDispatchBackToTheClientsPathIsRefused` (`AsyncContext.dispatch()` from a filter),
  `aPageSourceIsRefusedWhateverTheCaseOfItsExtension` (a file named `.jsp`, which `*.jsp` does not map),
  `aServletNamedJspIsReportedOnceWithAnEngine` (no warning).
- Cause: the default servlet refused only `WEB-INF/`, `META-INF/` and malformed paths; keeping pages away from it
  was left to the servlets mapped on the page patterns, which `*.jspf` never had and the name clash removed.
- Fix: `DefaultServlet` refuses a page source on the client's path, as a missing resource: a file whose name ends
  with `.jsp`, `.jspx` or `.jspf` (case-insensitive, for a resource whose name nothing checks; a file named `.jsp`
  too) or that a `jsp-property-group` pattern matches (read once in `init()` and not serialised: an instance
  deserialised and not initialised again refuses every client path, `DefaultServletSerializationTest`). The
  client's path is that of a client
  request (`404`), of a named forward or include, which keeps it and sets no `jakarta.servlet.forward.*` or
  `jakarta.servlet.include.*` attribute (`404`, an include throws `FileNotFoundException`), and of an async
  dispatch back to it (`AsyncContext.dispatch()`: its path is the `jakarta.servlet.async.*` one). A forward or an
  include by path, an async dispatch to another path and an error page are the application's choice and still
  reach the file, so that a dynamic `<jsp:include>` of an HTML fragment works
  (`anIncludeOrAForwardTheApplicationChoosesStillReachesTheFragment`). The page engine still serves
  the pages it maps (`aFragmentIsNeverSentAsItsSourceWithAnEngine`, `aPropertyGroupMappedOnTheEngineStillGoesToIt`).
  `WebAppDeployer.registerJspServlet` logs one `WARNING` when a servlet of the application holds the name `jsp`
  beside an engine: what happens (the pages answer `404`) and what to do (rename that servlet).
- Behaviour change: a `.jspf` (or other page source) that the default servlet used to send to a client as text is
  now `404`. With a servlet named `jsp`, the pages answer `404` instead of their source: the engine still does not
  serve them, rename that servlet.
- Status: Fixed.

## BUG-20261219-52 — A login posted to `j_security_check` from another site logs the visitor into the attacker's account

- Date: 2026-12-19.
- Status: fixed on `fix/foy-login-csrf`.
- Module: `foy-core` (`WebSecurity`, `LoginOrigin`, `WebAppDeployer`), `foy-api` (`WarningLimiter`), `foy-chappe`
  (`FoyChappeBoot.Builder.formLoginOriginCheck`), and the Vidocq runtime (`vidocq-runtime-foy-servlet-extension`).
- Symptom: the FORM login action had no defence against a cross-site post (login CSRF). A page of any site that
  auto-submits `<form method=POST action="https://app.example/j_security_check">` with its own `j_username` and
  `j_password` got the visitor's browser a `302` and a new session cookie holding the attacker's login: the visitor
  then used the application as the attacker (what they typed, uploaded or paid went to the attacker's account).
  Nothing checked a token, the `Origin`, or `Sec-Fetch-Site`; the default `SameSite=Lax` session cookie does not stop
  it, since the cookie set by the answer to a top-level navigation is stored. The same held for a Jakarta Security
  FORM mechanism, which answers `j_security_check` through `RequestAuthentication`.
- Repro: `FormLoginOriginEndToEndTest` (`foy-core`): `POST /j_security_check` with `Sec-Fetch-Site: cross-site`, or
  `Origin: https://evil.example`, and alice's credentials answered `302` and logged in;
  `LoginSessionsPerCallerTest.aLoginPostedFromAnotherSiteIsRefusedBeforeTheMechanism` (`kerckhoffs-foy`) for the
  Jakarta Security mechanism.
- Cause: `WebSecurity.admit` handed every `POST` to the login action to `FormAuthenticator.processLogin`, or to the
  `RequestAuthentication` runtime, whatever page it came from.
- Fix: `WebSecurity.admit` refuses with `403` a `POST` to `j_security_check` (where `readsLoginFormFirst` says a
  mechanism answers it: the container's FORM mechanism or any `RequestAuthentication` runtime) whose
  `Sec-Fetch-Site` is `cross-site`, or that carries an `Origin` that is neither `null` nor the server's own: the
  scheme, host and port of the request, a missing port standing for the scheme's default (`LoginOrigin`). The
  refusal comes after the transport check and before the credentials are decoded, the mechanism is asked, or a
  session is created or changed; the form bytes are still read before the session access, as BUG-20261214-27 needs.
  `same-origin`, `same-site` and `none` pass, `Origin: null` passes unless the fetch is cross-site, and a post with
  neither header passes (older clients, tools). A refusal is logged at `WARNING` once a minute at most, the others at
  `DEBUG` (`WarningLimiter.log`, which the unavailable-servlet warning now uses too), with each header value cut at
  64 characters and its control characters escaped; the line is built only when it is logged. When only the scheme
  of the `Origin` differs from the request's (a TLS-terminating proxy that forwards over plain HTTP without telling
  Foy), the warning says so and names the two ways out. The check reads the canonical path, so
  `/x/../j_security_check` and `/j_security_check;jsessionid=...` are checked too. The context parameter
  `io.vidocq.foy.security.form-login-origin-check` (`true` or `false`, ignoring case; absent or blank is `true`;
  another value stops the deployment, naming it) turns the check off; `FoyChappeBoot.Builder.formLoginOriginCheck`
  sets it, and the Vidocq key `vidocq.servlet.form-login-origin-check` (same values; another one stops the start,
  naming the key) sets that builder option.
- Decision: on by default. A login form served by the application itself is same-origin, and the Servlet TCK sends
  neither header. Foy reads no forwarding header: behind a proxy that changes the scheme, host or port, the request
  must reach Foy with the ones the browser used (the Vidocq runtime does it for a trusted proxy), or the check must
  be turned off. A per-session login token was not chosen: it needs the login page to carry it, which a page of the
  application does not do today.
- Behaviour change: a login posted to `j_security_check` from another site, or through a proxy that rewrites the
  scheme, host or port without telling Foy, answers `403` where it logged in.
- Tests: `LoginOriginTest`, `FormLoginOriginEndToEndTest` (`foy-core`); `WarningLimiterTest` (`foy-api`);
  `FoyChappeBootInitParameterTest`
  (`theLoginOriginCheckIsAnInitParameter`); `LoginSessionsPerCallerTest`
  (`aLoginPostedFromAnotherSiteIsRefusedBeforeTheMechanism`, `kerckhoffs-foy`); `ServletSecurityTest`
  (`theLoginOriginCheckKeyReachesFoy`, `aBadLoginOriginCheckFlagNamesItsKey`), `ServletSettingsTest`.
## BUG-20261219-53 — Anonymous sessions held in use by slow request bodies fill the live session limit, and new sessions answer `503`

- Date: 2026-12-19.
- Module: `foy-core` (`SessionManager`, `HttpSessionImpl`, `HttpServletRequestImpl`).
- Symptom: a request uses the session it names from the moment the container handles it, before anything reads
  its body, until its pipeline ends, and a session in use never made room at the live session limit
  (`maxActiveSessions`, 10,000 by default). BUG-20261214-27 read the form of the FORM login action first, but any
  other request still held its session: a client without an account opens as many anonymous sessions as the limit
  (plain GETs of a FORM-protected URL), then on each sends a `POST` to any servlet that reads its form (or an
  upload, or reads a large response slowly), trickling the body a byte every few seconds over a few HTTP/2
  connections. Every session stays in use, so every new visitor's challenge, every `getSession(true)` and every
  FORM login answer `503` for as long as the client keeps sending.
- Repro: `FormAuthenticationEndToEndTest.anonymousSessionsHeldInUseBySlowBodiesStillLetNewVisitorsInAndLogIn`
  (`foy-core`): a FORM application with `maxActiveSessions(3)`, three anonymous sessions, each held in use by a
  `POST /slow` whose body blocks once read; a new visitor got `503`. `AnonymousSessionsInUseTest` (three sessions
  created for requests still running, then `createNew()`: `TooManySessionsException`).
- Cause: `HttpSessionImpl.claimEviction` answers `IN_USE` and `claimLeastRecentlyUsed` `KEPT` for a session in use,
  and `SessionManager.reservePlace` had no other choice before refusing.
- Fix: a last choice, after the first (idle, never joined or empty) and the second (idle, least recently used): the
  least recently used *anonymous* session in use. Anonymous means that it holds no login (neither note), is counted
  for no caller (`loginCaller`), and that no request with an authenticated caller uses it: `bindIdentity` marks the
  session of the request (`HttpSessionImpl.useByCaller`), a request with a caller creates its session marked
  (`createForAuthenticatedRequest`), and a `RequestAuthentication` that answers the request itself (a FORM login
  that redirects, `ResponseSent`) marks it as soon as its `holdsLogin` says the session holds the login; the mark
  lasts until no request uses the session any more. The scan that collects the 64 least
  recently used idle sessions also collects the 64 least recently used anonymous ones in use, queued after the idle
  ones; a candidate used since the scan (begin or end of an access) is skipped. `claimAnonymousInUse` claims it under
  the session's monitor, where every other claim and `useByCaller` are made: the end is completed once through the
  regular path (`sessionDestroyed`, unbinding, store, count of live sessions), on the creating thread. A session
  anonymous in use wakes the scan of a creation refused before (created for a request, or logged out while in use);
  logged-in requests still never do. A WARNING line, at most once a minute, says when sessions in use end.
  The request that used the session runs on: from the claim, `getSession(false)` answers `null`,
  `isRequestedSessionIdValid()` `false`, `getSession(true)` creates a new session, no cookie names the ended one,
  and its end marks no login on it (`HttpSessionImpl.isGone`). Through a reference the application holds,
  `setAttribute` and `removeAttribute` throw `IllegalStateException` from the claim on (checked under the monitor the
  claim takes, so a value is either set before the unbinding starts, and unbound with it, or refused), from every
  thread but the one that ends the session, whose `sessionDestroyed` listeners may still change the attributes;
  `invalidate()` throws too (never twice), and every other call once the end completed, as after any invalidation.
  A FORM login of the container on such a request binds its identity first, so it either protects the session or
  finds none and creates a new one; it never rotates or writes into a session being ended.
- Decision: no bound per client address (defeated by many addresses, and wrong behind a NAT or a proxy, where
  many users share one). Without any anonymous session to end, the creation is still refused (`503`).
- Behaviour change: at the limit with every session that holds no login in use, an anonymous request loses its
  session while it runs (cart, CSRF token, saved FORM target), where new sessions were refused. Sessions that hold a
  login, or that an authenticated request uses, are never ended under a request, as before. The order is the least
  recently used first, a choice made on purpose: a client that keeps its own sessions recent (a new request on each
  as soon as one ends) gets the anonymous sessions in use of real visitors ended before its own; it still cannot
  reach a logged-in session. The `sessionDestroyed` and `valueUnbound` listeners, and the `@PreDestroy` of its
  `@SessionScoped` beans, may run on the creating thread while the request that used the session still runs.
- Tests: `AnonymousSessionsInUseTest` (order, idle first, login, caller, authenticated request, id change, what the
  request sees, writes refused while the end runs, scan memo, concurrent evictions on virtual threads with four
  places for sixteen requests that hold their sessions in use at once (a phaser, no sleep), sessions ending under their requests, each ended once, each value set unbound once
  if and only if its session ended, an exact count; an eviction during a request running on another thread),
  `SessionLimitTest` (the in-use cases now use an authenticated request), `FormAuthenticationEndToEndTest`
  (`anonymousSessionsHeldInUseBySlowBodiesStillLetNewVisitorsInAndLogIn`,
  `sessionsInUseByLoggedInUsersStillRefuseNewSessions`, `aSessionAnAuthenticatedRequestCreatedIsNotEndedWhileItRuns`),
  `RequestAuthenticationEndToEndTest.theSessionOfALoginTheRuntimeAnswersIsNotEndedWhileTheLoginRuns`.
- Not covered: inside `validateRequest`, before it returns its outcome, a Jakarta Security mechanism works on a
  session that is still anonymous; as the newest session in use, it is the last one chosen, but a flood can still
  reach it in that span. Rate limiting stays with the operator.
- Status: Fixed.

## BUG-20261216-02 — A session listener that throws keeps the WebSocket container from closing a logged-out WebSocket

- Date: 2026-12-16.
- Module: `foy-core` (`ListenerRegistry`, `HttpSessionImpl`), `foy-api` (`SessionWatch`), `foy-websocket`
  (`HttpSessionWatch`).
- Symptom: the WebSocket container closes the WebSockets an HTTP session authenticated when that session ends
  (BUG-20261212-10), through a session listener it registers. Foy called the session listeners one after the other
  with no isolation, `sessionDestroyed` in reverse order of registration: an application `HttpSessionListener`
  registered after the WebSocket container's (any listener added by the application's own listeners, for instance)
  that throws from `sessionDestroyed` kept it from hearing the end, and the WebSocket stayed open with its principal
  after the logout page invalidated the session. An `HttpSessionIdListener` registered first that throws left the
  WebSocket filed under the old id, so the end of the session missed it later. The same held for every other event:
  one throwing `sessionCreated`, attribute (session, context, request) or `HttpSessionBindingListener` callback
  skipped every listener after it.
- Repro: `HandshakeEndToEndTest.aFailingSessionListenerOfTheApplicationDoesNotKeepTheWebSocketOpen`
  (`foy-websocket`): a FORM application that adds an `HttpSessionListener` failing in `sessionDestroyed`; log in,
  open the WebSocket, invalidate the session: no Close frame came. `ListenerIsolationTest` (`foy-core`) for each
  event, `HttpSessionImplTest.aFailingBindingListenerKeepsNoAttributeListenerFromHearingTheChange`.
- Cause: the `fire*` methods of `ListenerRegistry` for session and attribute events, and `HttpSessionImpl`'s
  binding calls, looped without catching anything; the WebSocket container's listener was an ordinary one.
- Fix: every session or attribute listener is told whatever the ones before it threw (`ListenerFailures`): the first
  `RuntimeException` is rethrown once all were told, the later ones suppressed in it, so the callers handle it as
  before (`sessionCreated` still ends the new session and fails `getSession`, an invalidation still logs and
  completes, `setAttribute` and `changeSessionId` still throw it); an `Error` propagates at once, as before. A
  listener implementing the new `foy-api` interface `io.vidocq.foy.spi.session.SessionWatch` is told of each session
  creation, id change and end before the application's listeners, so not even an `Error` of theirs makes it miss
  one; the WebSocket container's `HttpSessionWatch` is one. The order among the application's listeners is unchanged
  (`sessionDestroyed` in reverse, the container's CDI listeners last).
- Behaviour change: a listener after a failing one is now told of the event, where it was skipped.
- Status: Fixed.

## BUG-20261216-03 — A thread the application keeps past `service()` reads the next request of an HTTP/1.1 connection

- Date: 2026-12-16.
- Status: fixed on `fix/foy-http1-request-end`. Closes BUG-20261212-16.
- Module: `foy-core` (`ChappeServletBridge`, `InputHandBackResponse`, `ExchangeHold`, `HttpServletRequestImpl`).
- Symptom: over HTTP/1.x, a servlet that hands its `HttpServletRequest` to a thread of its own without calling
  `startAsync()`, and returns, leaves that thread reading Chappe's connection-scoped `Request` live. Once the
  response was written, Chappe parses the next request of the keep-alive connection into that `Request`: the thread
  read the next request's method, URI, headers, cookies and parameters (behind a proxy that reuses its connections,
  another user's `Authorization` or session cookie). Only a request that opened an async cycle kept its own copy
  (BUG-20261205-87). Worse, when the head of a committing response could not be built (a `RuntimeException` while
  building it, such as a session cookie whose name the cookie rules refuse), Chappe answered its own 500 at once and
  kept the connection: the servlet still running, its filters, its `requestDestroyed` listeners and the copy of an
  async request read the next request.
- Repro: `StrayThreadAfterTheExchangeEndToEndTest`: `GET /first` with `X-User: alice` starts a virtual thread and
  returns; `GET /second` with `X-User: bob` follows on the same connection; while it is in service, the thread reads
  the first request: it got `GET /second bob ... bob` (buffered, committed, 204, with trailer fields, after an error
  page, after an `Error` that escaped the servlet, through a forward or an include, pipelined in one write). With a
  failed commit, the servlet itself read `bob` while it still ran
  (`aFailedCommitHoldsTheNextRequestUntilThePipelineEnded`).
- Cause: nothing marked the end of a non-async request's exchange. Doing it at the end of the pipeline is too early:
  a buffered response's trailer supplier runs after the pipeline, when Chappe writes the last chunk, and may still
  read the request. A failed commit failed the head, so nothing of Foy's held the exchange.
- Fix: on HTTP/1.x every response of a servlet request is wrapped so that its body's release, which Chappe runs once
  the response and its trailers went out and before it recycles its `Request`, ends the requests: a request that kept
  no copy then reads as `EndedRequest`, every read throwing `IllegalStateException`. A committed response's requests
  end there only once the pipeline ended (otherwise Chappe closes the connection and reads no next request, and the
  servlet still running keeps its request); when Chappe answers a failed pipeline on its own, the requests end before
  it gets the failure. A failed commit over HTTP/1.x hands Chappe a 500 held as a committed body is (`ExchangeHold`,
  which now accepts a missing pipe): the next request waits for the pipeline, then is served. An async request keeps
  reading its copy; HTTP/2 is unchanged (a request per stream). No Chappe change: `Body.release()` already runs on every exit after a handler returned a response. Cost on the hot path: one
  wrapper object per buffered HTTP/1.x response (the wrapper is now its own body and holds no lambda nor atomic, and
  a successful buffered response no longer streams over its requests, so a committed response allocates fewer
  objects than before), an uncontended write lock and one compare-and-set per request.

## BUG-20261216-01 — Session cookie names and attribute names, `<jsp-file>` servlet settings, and `serves` under an `AccessControl`

- Date: 2026-12-16.
- Status: fixed on `fix/foy-cookie-jsp-setname`.
- Module: `foy-core` (`VidocqSessionCookieConfig`, `CookieCodec`, `DescriptorMerger`, `WebAppDeployer`,
  `WebSecurity`).
- Symptoms:
  1. `SessionCookieConfig` attribute names were case-sensitive, although its Javadoc says they are not. With
     `<attribute-name>samesite</attribute-name>` `Strict` in `<cookie-config>`, the session cookie carried
     `SameSite=Strict` (the `Cookie` it is built into is case-insensitive) but `getAttribute("SameSite")` answered
     `null`, so a component that follows the session cookie's `SameSite` by asking for it read nothing and fell back
     to a weaker default. Two spellings of one name made two entries in `getAttributes()`, and a `null` value was
     kept as an entry instead of removing the attribute.
  2. `SessionCookieConfig.setName` (and `setAttribute("Name", ...)`, and the name given to `setAttribute`) accepted
     any text. A name a `Cookie` cannot carry (empty, a control character, a space, `;`, `,`, `=`, a non-ASCII
     character) failed only when the session cookie was created, at the commit of every response that carries one.
  3. A `<jsp-file>` servlet lost its descriptor `<multipart-config>` (the merge passed `null`), contrary to the
     reference page; and a disabled one (`<enabled>false</enabled>`) had no registration at all, so
     `getServletRegistration(name)` answered `null` and its run-as role was not reported.
  4. Under an `AccessControl` policy that refuses an anonymous caller a path no descriptor constraint guards,
     `ChappeServletBridge.serves` still decided from whether a file existed there: on a shared prefix, an existing
     file got the policy's refusal and a missing one went to the next mount, which told which files exist
     (the gap BUG-20261212-19 left open).
  5. An `HttpOnly` attribute (`<attribute-name>HttpOnly</attribute-name>` `true` in `<cookie-config>`, or
     `setAttribute("HttpOnly", "true")`) was kept as a plain attribute: `isHttpOnly()` still answered `true`, but
     the session cookie copied the attribute after its flag, and a `Cookie` is `HttpOnly` only when that attribute
     is empty, so the session cookie went out without `HttpOnly`, readable from scripts. An empty `Secure` attribute
     turned `Secure` off. `getAttribute` and `getAttributes()` left out the settings of the dedicated setters.
- Repro: `SessionCookieConfigNamesTest` (`foy-core`): `setAttribute("samesite", "Strict")` then
  `getAttribute("SameSite")` answered `null`; `setName("a b")` was accepted; `setAttribute("httponly", "false")`
  left `isHttpOnly()` `true`. `WebAppModelElementsEndToEndTest.aDescriptorAttributeIsReadBackWhateverItsCase`,
  `aDescriptorHttpOnlyAttributeKeepsTheCookieHttpOnly` (`Set-Cookie: JSESSIONID=...; Path=/; SameSite=Lax`),
  `anInvalidDescriptorCookieNameStopsTheDeployment`, `aJspFileServletKeepsItsMultipartConfig`,
  `aDisabledJspFileServletIsDeclaredWithItsRunAs`;
  `ServesRequestTest.aPathTheAccessControlRefusesToAnonymousCallersIsServedWhetherOrNotAResourceExistsThere`.
- Cause: the attributes were a `LinkedHashMap`; `setName` stored the name unchecked; the `<jsp-file>` branch of
  `DescriptorMerger.mergeXmlServlet` hard-coded a `null` multipart configuration, and
  `WebAppDeployer.registerDisabledServlets` skipped a declaration without a class; `WebSecurity.guards` asked the
  constraint table only.
- Fix: the attributes are a `TreeMap` ordered by `String.CASE_INSENSITIVE_ORDER` (another spelling replaces the value
  and keeps the name first set; a `null` value removes the attribute; the session cookie's attributes were already
  emitted in that order by `Cookie`). `CookieCodec.checkCookieName` and `checkAttributeName` apply the rule of the
  `Cookie` constructor and of `Cookie.setAttribute`, the ones that failed at the commit, and throw an
  `IllegalArgumentException` that quotes the name with every character outside printable ASCII escaped and at most
  64 characters; `setName`, `setAttribute("Name", ...)` and `setAttribute` use them, after the
  `IllegalStateException` of an initialised context. A `<jsp-file>` servlet takes its descriptor
  `<multipart-config>`; a disabled one is registered disabled, without a class name, with its run-as role.
  `WebSecurity.guards` also asks an installed `AccessControl` for an anonymous caller: a refusal, or an exception
  (fail closed, logged once as a `WARNING` naming its class), guards the path. `Secure` and `HttpOnly` attributes
  set the flags (an empty value or `true` in any case is on, another value off), and `getAttribute` /
  `getAttributes()` answer `Domain`, `Path`, `Max-Age`, `Secure` and `HttpOnly` once set; the session cookie copies
  only the attributes set by name (`customAttributes()`). A `<cookie-config>` name refused names
  `<cookie-config><name>`; a quoted name escapes `"` too.
- Behaviour change: an invalid session cookie name stops the deployment (from `<cookie-config>`) or throws at the
  setter, instead of failing every response with a session cookie. An `HttpOnly` attribute `true` keeps the session
  cookie `HttpOnly`; an empty `Secure` attribute turns `Secure` on. On a shared prefix with the servlets asked first,
  a path an `AccessControl` refuses to anonymous callers no longer reaches the next mount, whether or not a resource
  exists there; a policy that refuses anonymous callers everywhere (or throws) takes the whole prefix, and a
  signed-in user then gets Foy's `404` for what the later mount serves.
- Not done: a `RequestAuthentication` runtime is still not asked by `serves` (it needs the request).

## BUG-20261214-28 — WebSocket: the same-origin check could not refuse an `http://` page on a TLS server

- Date: 2026-12-14.
- Status: fixed on `fix/foy-websocket-origin-scheme` (opt-in; the default is unchanged). The default is on since
  BUG-20261219-47.
- Module: `foy-websocket` (`OriginPolicy`, `HandshakeScope`, `WebSocketInitializer`), and the Vidocq runtime
  (`vidocq-runtime-foy-websocket-extension`, `vidocq-runtime-chappe-webserver-extension`).
- Symptom: on a server that terminates TLS, a Jakarta WebSocket endpoint accepts a handshake whose `Origin` is the
  `http://` origin of the server's host: `Host: app.example.com` with `Origin: http://app.example.com`. A page served
  over plain HTTP from that host, which anyone on the network path can rewrite (the answer to a browser's first
  `http://` request, before HSTS), can then open an authenticated `wss://` WebSocket with the user's cookies
  (cross-site WebSocket hijacking). No setting could refuse it, in Foy or in the Vidocq runtime: Chappe's
  `WebSocketOrigins.requireSameScheme()` (BUG-20261213-12) had no configuration key, and Foy no equivalent.
- Repro: `OriginPolicy.parse(null).allows("http://app.example.com", "app.example.com")` is `true` for a handshake
  over TLS; end to end, the runtime behind a trusted proxy (`Forwarded: proto=https;host=shop.example`) answers `101`
  to `Origin: http://shop.example` on a Foy endpoint and on a native route
  (`FoyWebSocketForwardedTest.anHttpPageOfTheProxiedHttpsSiteOpensByDefault`).
- Cause: `OriginPolicy.isServerOrigin` compares host and port only, on purpose, so that a TLS-terminating proxy that
  keeps `Host` and forwards over plain HTTP (an `https://` origin on a cleartext connection) works by default; a
  `Host` without a port stands for the default port of the origin's scheme. The policy never knew whether the
  handshake was secure: `HandshakeScope` passed only the `Host` header.
- Fix: `OriginPolicy.requireSameScheme()` and `allows(origin, host, secure)`, with the rule of Chappe's
  `WebSocketOrigins`: the server's own origin must then also be `https` on a secure connection and `http` on a
  cleartext one, and a portless `Host` stands for the default port of the connection's scheme. `HandshakeScope`
  carries `request.isSecure()`. The context init parameter `io.vidocq.foy.websocket.require-same-scheme` (`true` or
  `false`, ignoring case; absent or blank is `false`; another value stops the deployment, naming it) turns it on.
  The Vidocq key `vidocq.websocket.require-same-scheme` (same values; another one stops the start, naming the key)
  sets that init parameter through `AllowedOriginsParameter` and Chappe's `requireSameScheme()` on the native routes
  in `ChappeServerBootstrap`; the startup report shows a `same scheme required` row. Listed origins keep matching
  their scheme and `*` stays any. The refusal WARNING says "the server origin on the scheme of the connection" when
  the option is on. `OriginParsersAgreementTest` checks that Foy and Chappe decide alike, with and without the
  option, on secure and cleartext connections.
- Decision: opt-in, default unchanged. On by default for secure connections would refuse nothing legitimate on a
  server that ends TLS itself, but the default must also hold behind a TLS-terminating proxy that forwards over
  plain HTTP: every browser handshake is then an `https://` origin on a cleartext connection and would be refused
  unless the proxy is trusted (`vidocq.http.proxy.trusted`), which no deployment had to declare so far. Reading a
  portless `Host` as the connection's default port only under the option follows the same reasoning: without it,
  that proxy's `Host: app.example.com` on a cleartext connection would mean port 80 and refuse
  `https://app.example.com`. Foy reads no forwarding header itself: behind a proxy, the request must reach Foy as
  secure, which the Vidocq runtime does for a trusted proxy.
- Tests: `OriginPolicyTest` (`theSchemeIsIgnoredByDefault`, `requireSameScheme*`, `theSameSchemeParameter*`,
  `anotherSameSchemeValueNamesTheParameter`), `OriginParsersAgreementTest`,
  `DefaultConfiguratorTest.theSameSchemeRuleSeesWhetherTheHandshakeIsSecure`, `HandshakeEndToEndTest`
  (`theServerOriginOnAnotherSchemeOpensByDefault`, `theSameSchemeParameterRefusesTheServerOriginOnAnotherScheme`,
  `aSameSchemeParameterThatIsNotABooleanStopsTheDeployment`), `FoyWebSocketExtensionTest` (same-scheme key),
  `ChappeServerEndToEndTest` (`theSameSchemeKey*`, `nativeRoutesIgnoreTheSchemeOfTheServerOriginByDefault`),
  `FoyWebSocketForwardedTest` (`anHttpPageOfTheProxiedHttpsSiteOpensByDefault`,
  `theSameSchemeKeyRefusesAnHttpPageOfTheProxiedHttpsSite`).

## BUG-20261214-27 — Login forms sent slowly hold anonymous sessions in use, and new sessions answer `503`

- Date: 2026-12-14.
- Symptom: a request uses the session it names from the moment the container handles it, before anything reads its
  body, until its pipeline ends; a session in use never makes room at the live session limit (`maxActiveSessions`,
  10,000 by default). The container's own FORM login action reads its form in that span. A client without any
  account opens as many anonymous sessions as the limit (plain GETs of a FORM-protected URL, keeping the cookies),
  then sends, on each, `POST /j_security_check` with a large `Content-Length` and a body trickled one byte every few
  seconds (a few HTTP/2 connections with many streams each are enough). Every session stays in use, so every new
  visitor's challenge or login answers `503` until the client stops. Chappe's `readTimeout` bounds each read, not the
  whole body, so a byte now and then keeps the read alive. The per-caller bound (BUG-20261214-16) does not apply:
  these sessions are anonymous and in use.
- Repro: `FormAuthenticationEndToEndTest.aLoginFormStillArrivingDoesNotHoldItsSessionInUse` (foy-core), on `main`
  before `fix/foy-anonymous-session-pin`: a FORM application with `maxActiveSessions(1)`, one anonymous session, a
  login `POST` on it whose body blocks once read; a new visitor then gets `503`.
- Cause: `ChappeServletBridge` calls `HttpServletRequestImpl.accessRequestedSession()` before the security check,
  and `FormAuthenticator.processLogin` (or a Jakarta Security FORM mechanism, through `RequestAuthentication`) reads
  `j_username`/`j_password` afterwards, with the session in use.
- Fix: the form of a FORM login action is read before the request uses its session. `WebSecurity.readsLoginFormFirst`
  says when (a path ending in `/j_security_check`, with the container's FORM mechanism or any installed
  `RequestAuthentication` runtime, such as Jakarta Security whatever its mechanism, and not a plain request a
  CONFIDENTIAL constraint refuses, whose credentials stay unread); the
  bridge then calls `HttpServletRequestImpl.readFormBodyFirst()` before `accessRequestedSession()`. Only the bytes
  are read, under `maxFormBodySize` as before; they are decoded when the parameters are first asked for, so the
  request encoding a listener sets still applies, and a failure of the read propagates then, once, as before.
  Alternatives considered: a deadline on the whole form read (Chappe has none; Foy can only check it between reads,
  each bounded by `readTimeout`) does not close the hole, since the client sends a new request on the same session
  as soon as one is cut, and the session is free only for that instant; a cap of in-use anonymous sessions per
  remote address is defeated by many addresses and wrong behind a proxy. `FormAuthenticationEndToEndTest`,
  `FormAuthenticatorTest.theLoginFormIsReadFirstOnlyAtALoginActionThatAMechanismAnswers`, `RequestBodyStateTest`.
- Behaviour change: on a `POST` to `j_security_check`, a `ServletRequestListener` that calls `getInputStream()` or
  `getReader()` gets an empty body (the container consumed it), and so does an application servlet mapped at
  `*/j_security_check` while the container's FORM mechanism or any Jakarta Security runtime is installed.
- Not covered (the same exposure, other ways in): a request still uses its session while the application reads its
  body slowly (an upload, a form posted to a servlet), and so does a login posted to the application's own URL (a
  Jakarta Security custom FORM mechanism, or a `loginToContinue` whose form posts elsewhere than `j_security_check`).
  A response larger than the response buffer is written inside the pipeline (`ChappeServletBridge`, before
  `endRequests`), so a client that reads a large public resource slowly (a trickled TCP window, or HTTP/2
  `WINDOW_UPDATE`) keeps its anonymous session in use: Chappe's write timeout follows progress, not the whole
  write. Bounding the total time of a body read or of a response, or rate limiting, stays with the operator, in
  front of the server. Separately, a login form above `maxFormBodySize` answers `500` (the security check fails
  closed), not `413`, before and after this fix.
- Status: Fixed.

## BUG-20261214-16 — One account fills the live session limit with logged-in sessions, and new sessions answer `503`

- Date: 2026-12-14.
- Symptom: a session that holds a login never makes room at the live session limit (`maxActiveSessions`,
  `vidocq.servlet.max-active-sessions`, 10,000 by default), and nothing bounded the logged-in sessions of one caller.
  A client with one valid account that logs in again and again without sending the session cookie back (each FORM
  login, container or Jakarta Security, creates a session; so does each request of a mechanism under
  `@AutoApplySession` that carries its own credential) fills the limit with sessions that never make room. Every later
  session creation, the FORM challenges and logins of other users included, then answers `503` until those sessions
  idle out (30 minutes by default).
- Repro: an application with the Jakarta Security FORM mechanism on Foy and `maxActiveSessions(50)`; 51 POSTs to
  `/j_security_check` with valid credentials and no cookie: the 51st answers `503`
  (`LoginSessionsPerCallerTest` in kerckhoffs-foy, on `main` before `fix/foy-sessions-per-account`).
- Cause: `SessionManager.reservePlace` ends only sessions that hold no login (`HttpSessionImpl.holdsLogin`), and
  `HttpServletRequestImpl.endSessionAccess` marks every session whose request ended authenticated, or that the
  `RequestAuthentication` hook says holds its login, with no count per caller.
- Fix: a new bound, `maxSessionsPerPrincipal` (`FoyChappeBoot.Builder.maxSessionsPerPrincipal`,
  `vidocq.servlet.max-sessions-per-principal`, default `10`, `-1` lifts it, `0` or below `-1` refuses the start).
  The mark of a session names its caller: the request's principal, or, for a request that ended without one (the login
  request of a FORM mechanism, which redirects), the caller the hook names through the new
  `RequestAuthentication.loginCaller(HttpSession)` (`null` by default: not counted; Kerckhoffs names the caller of its
  FORM mechanisms and of `@AutoApplySession`). `LoginsPerCaller` keeps the sessions of each caller, oldest login first,
  under one lock; when a caller holds one more than the bound, its oldest idle sessions are claimed under that lock,
  leave the index and are invalidated outside it through the regular path (`sessionDestroyed`, unbinding, store and
  count), once. A session in use by a request is never ended by the bound: the caller stays above it while such
  requests run, and the end of its next request applies it again. A session whose invalidation was claimed is never
  counted again. A session is
  tracked by its object, so an id change keeps it; it is forgotten on logout, on a login as another caller, and when
  it ends (invalidation, expiry, eviction, export, undeploy), and a caller without a session leaves the index.
  Anonymous sessions are unchanged. `SessionsPerCallerTest`, `RequestAuthenticationEndToEndTest`,
  `LoginSessionsPerCallerTest`.
- Behaviour change: a caller logged in on more than 10 browsers or devices at once is logged out of the oldest idle
  one (its next request there finds no session). A shared or service account that runs more than 10 requests at once,
  each with its own session, keeps them while they run and drops back to 10 idle sessions afterwards. Rate limiting of anonymous requests and of logins stays with the operator.
- Status: Fixed.

## BUG-20261212-20 — A CLIENT-CERT subject with a KELVIN SIGN gets the roles of the declared `k` subject

- Date: 2026-12-12.
- Symptom: `certificateUser("CN=kate, O=Example, C=FR", "admin")` also authenticates a distinct trusted certificate
  whose subject is `CN=Kate, O=Example, C=FR` (U+212A KELVIN SIGN), with the role `admin`. The same holds for
  U+212B ANGSTROM SIGN against `å` and U+2126 OHM SIGN against `ω`.
- Repro: `CertificateIdentityTest.aKelvinSignLookalikeSubjectIsRefused` (and the Angstrom and Ohm tests) on `main`
  before `fix/foy-client-cert-subject-fold`: the store accepts the lookalike certificate.
- Cause: `InMemoryIdentityStore` looks the subject up by its canonical `X500Principal` form, which folds Unicode
  compatibility characters, then checks a strict key meant to undo that folding. The strict key was the RFC 2253
  form passed through `String.toLowerCase(Locale.ROOT)`, which maps those three signs to ordinary letters, so both
  checks agreed.
- Status: Fixed. The strict key lower-cases ASCII `A`-`Z` only; every other character must be the same. Behaviour
  change: a non-ASCII letter of a declared DN must also match in case (`CN=Élise` no longer matches `CN=élise`).

## BUG-20261212-18 — A WebSocket close waits without limit behind a send to a slow reader

- Date: 2026-12-12.
- Symptom: the idle timeout, the asynchronous send timeout and `Session.close()` end nothing while a send to a peer
  that reads at a trickle is being written. Their Close frame waits on Chappe's write lock, which that send holds for
  as long as each 16 KiB slice of it completes within Chappe's write timeout: the session stays open, its single
  timer thread is parked (no later deadline fires), the thread that called `Session.close()` is held, and the
  application's further asynchronous sends to that session pile up. Only the undeploy cut such a connection.
- Repro: an endpoint whose `onOpen` sends 32 MiB asynchronously and sets `setMaxIdleTimeout(300)`; a raw client
  that completes the handshake and never reads. The idle timeout fires, and `onClose` does not run until Chappe's
  write timeout (30 s by default) fails a slice; a peer that reads one slice per write timeout keeps it open far
  longer. `SessionEndToEndTest.anIdleTimeoutCutsAPeerThatDoesNotReadWithinTheCloseTimeout`,
  `FoySessionCloseTimeoutTest`.
- Cause: `FoySession.close` calls `WebSocketPeer.close` on the caller's thread with no bound, and the SPI offered no
  way to cut the connection; the undeploy's own fallback to Chappe's `abort()` was not reachable from the session.
- Fix: `WebSocketPeer` gains `abort()` (a default no-op; Foy's Chappe bridge calls `WebSocket.abort()`). A close of
  the session starts a watch on a virtual thread: when its Close has not gone out within 5 s
  (`FoySession.CLOSE_TIMEOUT`), the close is settled as one whose write failed, so this side closed first and keeps
  its reason, and the connection is cut. The held send fails, the close returns, Chappe reports the cut and
  `onClose` hears the close's reason (1006 with `idle timeout`/`send timeout`, or the application's own). A close that
  goes out within the bound is unchanged.
- Status: Fixed.

## BUG-20261212-21 — The `security-role-ref`s and `run-as` of a `<jsp-file>` servlet are dropped

- Date: 2026-12-12.
- Symptom: a `web.xml` servlet declared with `<jsp-file>` loses its `<security-role-ref>`s and its `<run-as>`.
  `isUserInRole("A")` in the page tests the role `A` as it is instead of its `role-link`: a page that checks a role
  reference answers for a role the deployer never mapped (a user holding a role literally named `A` passes, a user
  holding the linked role fails), and `getRunAsRole()` of its registration answers `null`.
- Repro: on `main` before `fix/foy-jsp-file-security-refs`, a `web.xml` with `<servlet><servlet-name>page</servlet-name>
  <jsp-file>/page.jsp</jsp-file><run-as><role-name>batch</role-name></run-as><security-role-ref><role-name>A</role-name>
  <role-link>auditor</role-link></security-role-ref></servlet>`: the merged model has no role-ref and no run-as for
  `page` (`DescriptorMergerTest.roleRefsAndRunAsOfAJspFileServletReachTheModel`).
- Cause: `DescriptorMerger.mergeXmlServlet` returns early for a `<jsp-file>` servlet, before `mergeServletRoles`.
- Status: Fixed. The `<jsp-file>` branch merges the descriptor's role settings like a `<servlet-class>` servlet (a
  page has no class, so no `@DeclareRoles` or `@RunAs`); the deployer already keys both by servlet name, which the
  page servlet keeps.

## BUG-20261212-15 — Only the first `Cookie` field is read: on HTTP/2 the session cookie can be missed

- Date: 2026-12-12.
- Symptom: `getCookies()` parsed `getHeader("Cookie")`, the first field only. An HTTP/2 client may send one `Cookie`
  field per cookie (RFC 9113 section 8.2.3, as browsers do), and Chappe hands the fields over separately. When the
  session cookie was not in the first field, the request had no session id from a cookie: a `;jsessionid=` of the
  URL was used instead, which the session cookie should override, `encodeURL` kept rewriting URLs with the id, and
  cookie sessions did not work for that client.
- Repro: `CookieFieldsTest` (`foy-core`): a request with the fields `theme=dark` and `JSESSIONID=fromcookie` and the
  URL id `fromurl` answered `fromurl` to `getRequestedSessionId()`, and `getCookies()` held `theme` only.
- Cause: `HttpServletRequestImpl.getCookies` read one field.
- Status: FIXED on `fix/foy-cookie-serialisation`. `getCookies()` parses every `Cookie` field, in the order received,
  as one header joined with `"; "`. `getHeader("Cookie")` still answers the first field, as for any header.

## BUG-20261212-14 — A `';'` in a cookie value, path, domain or attribute adds `Set-Cookie` attributes

- Date: 2026-12-12.
- Symptom: `addCookie` and the session cookie refused control characters and characters above U+00FF only, then
  concatenated the value, path, domain and attribute values into the `Set-Cookie` line. A `';'` in any of them
  started a new attribute: an application that copies request data into a cookie
  (`new Cookie("theme", request.getParameter("theme"))`) let a link set `Domain`, `Path`, `Max-Age` or any other
  attribute of that cookie (`theme=dark; Domain=example.com; Max-Age=31536000`). Other containers refuse such a value.
- Repro: `CookieCodecSemicolonTest` and `SessionCookieConfigSemicolonTest` (`foy-core`): the cookies were serialised,
  the session cookie settings accepted.
- Cause: `CookieCodec.checkSerializable` applied the header value rule only, which allows `';'`; the
  `SessionCookieConfig` setters checked nothing, so a bad session cookie setting failed only when a response sent it.
- Status: FIXED on `fix/foy-cookie-serialisation`. `addCookie` (and the serialisation) throws
  `IllegalArgumentException` for a `';'`, CR, LF or other control character, or a character above U+00FF, in the
  name, value, path, domain or an attribute; the `SessionCookieConfig` setters (`setPath`, `setDomain`,
  `setAttribute`, and the descriptor's `<cookie-config>`) apply the same rule when called. Space, `','`, `'"'` and
  `'\'` in a value are still emitted as given (no encoding).

## BUG-20261212-11 — `logout()` without an invalidation leaves an authenticated WebSocket open

- Date: 2026-12-12.
- Symptom: `HttpServletRequest.logout()` clears the identity of the request and of the session, and keeps the
  session (FORM included). A WebSocket opened under that session while it was logged in stays open, and its
  `Session.getUserPrincipal()` still answers the user, until the session is invalidated or expires
  (BUG-20261212-10) or the peer leaves.
- Repro: a FORM-protected endpoint; log in, open the WebSocket with the session cookie, then call `logout()` in a
  request of that session without invalidating it: the WebSocket keeps receiving and sending.
- Cause: a logout fires no event the WebSocket container can observe through the Servlet API: `foy-websocket`
  depends on the Servlet API and `foy-api` only, and `WebSecurity.loggedOut` (`foy-core`) tells nobody.
- Status: Fixed (2026-12-16, with BUG-20261216-02). `HttpServletRequest.logout()` (programmatic, or the logout of a
  Jakarta Security mechanism, which goes through it) calls `HttpSessionImpl.forgetLogin`, which tells the
  `SessionWatch`es of the application (`ListenerRegistry.fireLoggedOut`, a new `foy-api` interface). The WebSocket
  container's watch then closes every WebSocket that session authenticated with 1008 `the user logged out`, and
  their `getUserPrincipal()` answers `null` (`Endpoint.onClose` hears 1006 with that reason). They no longer follow
  the session: a later invalidation closes nothing again, and a WebSocket opened after a new login is watched anew.
  WebSockets of the same user under another HTTP session stay open. A runtime `cleanSubject` that throws (an
  unreachable remember-me store) no longer skips it: the identity and the login are cleared, the watches told, then
  the failure propagates. A container login as another caller on a session that holds one (a FORM
  `j_security_check` or `login()` with the session cookie) is a logout of the previous caller first
  (`WebSecurity.loggedIn`), so that caller's WebSockets close the same way; a login again as the same caller keeps
  them. `HandshakeEndToEndTest.anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionLogsOut`,
  `aLogoutClosesOnlyTheWebSocketsOfItsHttpSession`, `aLogoutThenAnInvalidationClosesTheWebSocketOnce`,
  `aLoginAsAnotherUserOnTheSameHttpSessionClosesTheWebSocketsOfThePreviousOne`,
  `aLoginAgainAsTheSameUserKeepsTheWebSocketOpen`, `HttpSessionImplTest.aLogoutTellsTheSessionWatches`,
  `RequestAuthenticationEndToEndTest.aLogoutWhoseCleanupFailsStillTellsTheSessionWatches`. Not covered: a handshake
  that runs while another request logs the same session out may open a WebSocket after the logout's watch ran, which
  keeps its principal (BUG-20261219-49, fixed for a logout after the handshake built its WebSocket session); a logout on another node of a clustered `SessionStore` fires nothing on this one; a Jakarta
  Security mechanism under `@AutoApplySession` that identifies another caller on a session keeping one (Kerckhoffs'
  `AutoApplySessionSupport` replaces its session attribute) tells Foy nothing, so the WebSockets of the previous
  caller stay open: Kerckhoffs depends on the Jakarta APIs only and has no hook to Foy for it.

## BUG-20261212-10 — A WebSocket keeps its principal and stays open after its HTTP session ends

- Date: 2026-12-12.
- Symptom: a WebSocket whose handshake ran authenticated within an HTTP session (a FORM login, `login()`, a
  Jakarta Security mechanism that keeps its caller in the session) stays open when that HTTP session is invalidated
  or times out, and `Session.getUserPrincipal()` keeps
  answering the user. Every HTTP request with the session cookie is refused from then on, but the open WebSocket
  keeps receiving the endpoint's pushes and sending messages as that user, for as long as the peer keeps it open.
  Jakarta WebSocket 2.2 section 7.2 asks the container to close it with 1008.
- Repro: `HandshakeEndToEndTest.anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionIsInvalidated` and
  `anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionTimesOut` (`foy-websocket`): no Close frame came, and
  the principal was still there.
- Cause: `FoySession` copied the principal of the handshake into a final field and kept no link to the HTTP
  session; nothing in `foy-websocket` listened to the end of an HTTP session.
- Status: FIXED on `fix/foy-ws-principal-lifecycle`. `WebSocketInitializer` registers one `HttpSessionWatch`
  (`HttpSessionListener` and `HttpSessionIdListener`) per application; `FoyServerContainer` keeps the open
  sessions whose handshake had a principal and an HTTP session, by the id of that session, following
  `changeSessionId` (`anAuthenticatedWebSocketFollowsItsHttpSessionAcrossAnIdChange`, and an id change that runs
  while the watch registers moves it). When the session is destroyed, each such WebSocket session answers `null` to
  `getUserPrincipal()` at once and closes with 1008 `the HTTP session ended`, on a virtual thread of its own so the
  invalidating thread never waits for a peer; `Endpoint.onClose` hears 1006 with that reason, as for every close of
  the container. Any `sessionDestroyed` counts: an invalidation, an expiry, an eviction at the live session limit
  (the least recently used session that holds no login, when no anonymous one can make room), the undeploy.
  `sessionDestroyed` runs while the HTTP session is still valid, so the id of a session whose end began stays in a
  small map until the session reads invalid, and a watch that registers meanwhile sees it
  (`HttpSessionWatchTest.anEndStillRunningWhenTheWatchRegistersClosesTheSession`); a session already invalid when
  the WebSocket opens closes it at once
  (`anAuthenticatedWebSocketWhoseHttpSessionEndedBeforeItOpenedClosesAtOnce`). The session of the handshake counts
  whichever mechanism authenticated it, except the container's BASIC and CLIENT-CERT, which authenticate every
  request anew (`aBasicWebSocketStaysOpenWhenAnHttpSessionOfTheApplicationEnds`); a Jakarta Security mechanism
  reports the auth type `HTTP` whatever it is, so its WebSockets are tied to the session of the handshake. A
  WebSocket without a principal is left open (`anAnonymousWebSocketStaysOpenWhenItsHttpSessionIsInvalidated`).
  With a clustered or custom `SessionStore`, an invalidation on another node fires no `sessionDestroyed` on this
  one, and its WebSockets here stay open until this node ends the session. `logout()` without an invalidation is
  BUG-20261212-11. A failing application listener that kept the watch from running is BUG-20261216-02 (fixed).
  Still open: a session that leaves
  through an export or a custom `SessionStore` fires no destroy event, so a closed socket filed under a new id can
  stay in the index for the container's life (small, and closing it again does nothing).

## BUG-20261212-13 — Request field values reach the server log raw, CR and LF included, through exception messages

- Date: 2026-12-12.
- Symptom: an HTTP/2 client sends field values byte for byte, CR, LF and NUL included (Chappe does not refuse them
  yet). Foy put such a value into an exception message: the `UnsupportedEncodingException` of `getReader()` for an
  unknown `Content-Type` charset, the `IllegalArgumentException` of `getDateHeader`, the `NumberFormatException` of
  `getIntHeader`, the `ServletException` of `getParts()` on a request that is not `multipart/form-data` (its
  `Content-Type`), the `duplicate parameter` message of a multipart header, the `IOException` of `Part.write` for a
  refused file name (often the client's submitted file name) and of a deleted part (its name). Unhandled, the
  exception is logged at `ERROR` with its message, and a value such as `x\r\n[INFO ] login of admin accepted` adds
  a forged record to the server log.
- Repro: `HeaderValueInExceptionMessageTest`,
  `MultipartParameterSyntaxTest.aDuplicateParameterNameIsEscapedInTheMessage`,
  `PartStorageTest.aRefusedFileNameIsEscapedInTheMessage` and `PartImplTest.aDeletedPartNameIsEscapedInTheMessage`
  (`foy-core`): the messages held the raw CR and LF.
- Cause: the request value went into the message unescaped. The bridge logs the throwable, its message included.
- Status: FIXED on `fix/foy-error-message-disclosure`. `ControlCharacters.escape` turns each C0 control, DEL, C1
  control and U+2028/U+2029 into a Java Unicode escape (`\u000d`) and doubles a backslash, so the message stays one
  line, still shows the value, and a literal `\u000d` sent by the client stays apart from an escaped CR; the
  messages above use it (`setCharacterEncoding` too). A value with no backslash and no such character keeps the
  message it had. Since BUG-20261210-51, `getContentLengthLong()` never throws on a malformed Content-Length, and
  Chappe refuses an HTTP/2 `content-length` that is not one decimal value. Still open, in Chappe: an HTTP/2 field
  value holding CR, LF or NUL is not refused as malformed (RFC 9113 section 8.2.1), so an application that logs a
  header itself still writes it raw.

## BUG-20261212-12 — The message of an `UnavailableException` is sent to the client in the 404 or 503 body

- Date: 2026-12-12.
- Symptom: a servlet whose `init()` threw `UnavailableException("cannot reach db-internal:5432")` answered every
  later request with that message in the default error page (`HTTP Status 503 - cannot reach db-internal:5432`).
  The same for an `UnavailableException` thrown while serving, or the cause of the exception thrown, with no error
  page mapped; that one was not logged either. The message is the application's, and often names a back end: host
  names, accounts, paths, sent to any client, where the plain 500 of any other failure keeps its message on the
  server.
- Repro: `WebAppDeployerEndToEndTest.anInitUnavailableMessageIsNotSentToTheClient` and
  `aServiceUnavailableMessageIsNotSentToTheClient` (`foy-core`): the bodies held `db-internal`.
- Cause: `InitFailureServlet` and `ChappeServletBridge.answerWithoutErrorPage` called `sendError(status, message)`.
- Status: FIXED on `fix/foy-error-message-disclosure`. Both send the status alone. An `init()` failure is already
  logged at `WARNING` at deploy (per request at `DEBUG`); an exception thrown while serving is logged with its
  message, control characters escaped, at `WARNING` once a minute per servlet at most (`WarningLimiter`, the line
  gives the count held back since the previous one), the others at `DEBUG`, its stack trace at `DEBUG`
  (`aServiceUnavailableMessageIsLoggedEscapedOncePerMinute`). An error page mapped on the status still reads the
  message in `jakarta.servlet.error.message`, also through a response wrapper of a filter
  (`anErrorPageStillReadsTheInitUnavailableMessage`, `anErrorPageReadsTheInitUnavailableMessageThroughAResponseWrapper`).
  The answer without an error page now finds the `UnavailableException` at any depth of the causes, as the status
  did: two levels down, the status said 503 and the client got a plain 500. Documented in `usage.adoc` and
  `migration.adoc`.

## BUG-20261212-19 — On a shared prefix, which handler answers tells whether a protected static file exists

- Date: 2026-12-12.
- Symptom: when the servlets share a prefix with another mount and are asked before it (`vidocq.servlet.order`
  below the other mount's order), `ChappeServletBridge.serves` decided from the existence of a file, a welcome file or
  a directory whether the application takes a request, before any security constraint. Under a constraint served only
  by the container default servlet, an existing file got the constraint's answer (`401`, `403`, the login page) and a
  missing one went to the next mount (its `404`): an anonymous client could list the names of a protected area. The
  FORM login action `j_security_check`, which is no file, went to the next mount too.
- Repro: `ServesRequestTest.aConstrainedPathIsServedWhetherOrNotAResourceExistsThere` (`foy-core`): with
  `/admin/*` constrained to role `admin`, `serves` answered `true` for `/ctx/admin/secret.txt` and `false` for
  `/ctx/admin/missing.txt`.
- Cause: `serves` probed the resources without asking the constraint table.
- Status: FIXED on `fix/foy-serves-before-constraint`. `WebSecurity.guards` says whether a constraint gives the path
  and method excluded, role-based or confidential access, or whether it is the FORM login action; `serves` answers
  `true` for such a path before the resource probes, and the bridge denies it the same way whatever exists there. A
  directory one of whose welcome-file candidates is guarded is served the same way, and when no welcome file exists
  the handling re-dispatches to the first guarded candidate: its constraint answers as for an existing file, and an
  admitted client gets the `404` (`ServesRequestTest.aMissingGuardedWelcomeFileIsDeniedLikeAnExistingOne`).
  Behaviour change: on a shared prefix, a mount asked after the servlets no longer sees a request for a path the
  application's constraints guard; with the servlets first, a `/*` constraint hides every REST resource and static
  file of the prefix, and an extension constraint matching a welcome-file name (`*.html` with `index.html`) sends
  every path ending in `/` to Foy. An `AccessControl` or `RequestAuthentication` policy beyond the descriptor's constraints is not
  asked by `serves`. When a directory has no welcome file, the constraint of the first guarded candidate decides,
  not the one of the directory pattern itself: a directory excluded by an exact pattern while `*.html` is open to a
  role answers that role with `404` instead of `403`, and a `CONFIDENTIAL` guarantee set only on the exact
  directory pattern is not applied there (no content is revealed either way).

## BUG-20261212-16 — A thread the application starts without an async cycle reads the next request of the connection

- Date: 2026-12-12.
- Symptom: over HTTP/1.x, a servlet that hands its `HttpServletRequest` to a thread of its own without calling
  `startAsync()`, and returns, leaves that thread reading Chappe's connection-scoped `Request` live. Once the
  pipeline ended, Chappe resets that `Request` and parses the next request of the connection into it: the thread
  reads the next request's method, URI and headers (behind a proxy that reuses its connections, another user's
  `Authorization` or `Cookie`). The pipeline itself (servlet, filters after `chain.doFilter`, async cycles,
  `requestDestroyed` listeners) is not affected: since BUG-20261205-87 the exchange of a committed response, a
  `HEAD`, `204` or `304` and a body closed early included, ends only with the pipeline
  (`ExchangeEndsWithPipelineEndToEndTest`), and a request that opened an async cycle keeps its own copy.
- Repro: read in the code, not executed. `HttpServletRequestImpl.keepOwnCopy` returns at once for a request that
  never opened an async cycle; a servlet whose `Thread.ofVirtual().start(() -> { sleep; req.getHeader(
  "Authorization"); })` runs past `service()`, on a connection that pipelines `GET /next` with `Authorization:
  Bearer bob-token`, would read `Bearer bob-token`.
- Cause: only an async request swaps Chappe's `Request` for a copy (or an `EndedRequest`) when the pipeline ends.
  Swapping every HTTP/1.x request to an `EndedRequest` at that point is not enough on its own: a buffered
  response's trailer supplier, which Chappe runs after the pipeline and before it recycles the `Request`, may still
  read the request.
- Status: fixed by BUG-20261216-03 (`fix/foy-http1-request-end`). Servlet 6.1 section 3.13 leaves the use of a
  request object outside `service()` (without an async cycle) undefined: the request now reads as ended
  (`IllegalStateException`) once Chappe released the response, from a hook every HTTP/1.x response gets.

## BUG-20261211-24 — Two servlets that one `web.xml` maps on the same pattern are accepted

- Date: 2026-12-11.
- Symptom: section 12.2 forbids mapping one url-pattern to two servlets, but Foy accepts it within one `web.xml`: one
  of the two serves the pattern, and their constraints were combined. Two enabled servlets on `/api/*`, one with
  `@ServletSecurity` allowing `admin` and the other `user`, let a `user` reach the servlet meant for `admin`.
- Repro: on `main` before `fix/foy-side`, a `web.xml` that maps `AdminServlet` (`@ServletSecurity(@HttpConstraint(
  rolesAllowed = "admin"))`) and `UserServlet` (`rolesAllowed = "user"`) both on `/api/*`: a request as `user` to
  `/api/x` reaches `AdminServlet`.
- Cause: `ComponentMerger` checks duplicate mappings between fragments only, not within one descriptor.
- Status: FIXED on `fix/foy-servlet-leftovers-3`. `ComponentMerger.servletMappings` fails the deployment with a
  `ServletException` that names the pattern, both servlets and the descriptor, for `web.xml` as for one web fragment
  (which failed already, naming itself twice). Tests: `FragmentMergerTest.patternOnTwoServletsOfWebXmlFails`,
  `patternOnTwoServletsOfOneFragmentNamesThatFragmentOnce` and `patternRepeatedForOneServletOfWebXmlIsFine`.

## BUG-20261211-23 — Two different servlet constraints on one pattern combine into the weaker

- Date: 2026-12-11.
- Symptom: `ConstraintTable` combines the entries of one pattern as section 13.8.1 combines descriptor constraints,
  where one without an authorization constraint lets every request in. Two servlets' `ServletSecurityElement`s can
  cover one pattern: two enabled servlets that one `web.xml` declares on the same pattern (BUG-20261211-24), the page
  engine's `jsp` registration and an application servlet that took `*.jsp` from it before a constraint was set on it
  (BUG-20261210-151), and, since BUG-20261211-21 and -22, a disabled servlet on `*.jsp` or an application servlet on a
  `jsp-property-group` pattern. An element without roles, or with other roles, on one of them weakened the other's
  role constraint: the pages were served to anyone (200), or to the other servlet's roles.
- Repro: `PageTakeoverTest.twoDifferentConstraintsOnOnePatternFailTheDeployment` and
  `aConstraintOnTheEngineAfterATakeByAConstrainedServletFailsTheDeployment` (`foy-core`): the deployment went through.
- Cause: nothing compared the servlet elements put on one pattern.
- Status: FIXED on `fix/foy-side`. `ServletConstraints` feeds the servlet elements into the table and fails the
  deployment with an `IllegalStateException` naming the pattern and both servlets when a second, different element
  (compared by value: role semantic, transport guarantee, roles, per method) covers a pattern. The same element twice
  is kept once (`theSameConstraintTwiceOnOnePatternApplies`); a pattern a descriptor constraint targets is left to it
  (`aDescriptorConstraintOnThePatternLeavesNoConflict`). Chosen over keeping the stricter, which a role table cannot
  always express. Documented in `migration.adoc` (`servlet-constraint-overlap`).

## BUG-20261211-22 — A constraint on the `jsp` registration does not cover the `jsp-property-group` patterns

- Date: 2026-12-11.
- Symptom: with a page engine, the patterns of a `jsp-property-group` (`/pages/*`) are routed to the engine's `jsp`
  servlet ahead of any servlet mapping (Pages 4.0 section 3.3), but a `setServletSecurity` on
  `getServletRegistration("jsp")` covered only the patterns of its `getMappings()` (`*.jsp`, `*.jspx`): `/pages/admin`
  was served without it (200).
- Repro: `PageTakeoverTest.aConstraintOnTheEngineCoversItsPropertyGroupPatterns` (`foy-core`).
- Cause: `buildSecurity` put the element on the registration's patterns; the group patterns are added to the
  dispatcher only (`addJspPropertyGroupMappings`).
- Status: FIXED on `fix/foy-side`. `VidocqServletContext.patternsUnderServletSecurity` adds the group patterns for the
  engine's registration, as Tomcat, which maps them to its `jsp` servlet, covers them. `getMappings()` still lists
  `*.jsp` and `*.jspx` only. Documented in `migration.adoc` (`jsp-property-group-constraint`).
- Open: `setServletSecurity` on the `jsp` registration reports as conflicts (the patterns a descriptor constraint
  targets, which it leaves to that constraint) only `*.jsp` and `*.jspx`, never a `jsp-property-group` pattern.

## BUG-20261211-21 — A disabled servlet's `@ServletSecurity` or `setServletSecurity` is never applied

- Date: 2026-12-11.
- Symptom: a servlet declared with `<enabled>false</enabled>` that carries a role constraint (`@ServletSecurity` on
  its class, or `setServletSecurity` on its registration) left its patterns unprotected: on `*.jsp`, the page engine
  served `/admin.jsp` (200, since BUG-20261210-157; before, the default servlet sent its source); on `/admin/*`, the
  default servlet sent `/admin/report.txt` (200).
- Repro: `PageTakeoverTest.theAnnotatedConstraintOfADisabledServletCoversThePagesTheEngineServes`,
  `aConstraintSetOnADisabledServletCoversThePagesTheEngineServes`,
  `theConstraintOfADisabledServletCoversItsOtherPatterns` (`foy-core`).
- Cause: `WebAppDeployer.buildSecurity` read the constraints of the served servlets only.
- Status: FIXED on `fix/foy-side`. A constraint covers URLs, whatever answers them: `addDisabledServletConstraints`
  puts each disabled servlet's element (`setServletSecurity`, else the annotation) on the patterns its registration
  lists, including those the engine serves; a request without the role is refused before the engine or the default
  servlet sees it. A disabled `<jsp-file>` servlet has no registration, so no constraint. Documented in
  `migration.adoc` (`disabled-servlet-constraint`) and `usage.adoc` (`disabled-servlet-security`).

## BUG-20261210-157 — A disabled servlet mapped on `*.jsp` makes the default servlet send the pages as their source

- Date: 2026-12-11.
- Symptom: with a page engine, a servlet the descriptor declares with `<enabled>false</enabled>` and maps on `*.jsp`
  reserved the pattern, so the engine's `jsp` servlet did not get it; the disabled servlet is never served, and the
  default servlet answered `/admin.jsp` with 200 and the page's source (scriptlets and the secrets in them included).
- Repro: `PageTakeoverTest.aDisabledServletMappedOnThePagesLeavesThemToTheEngine` (`foy-core`): the body was the page
  source.
- Cause: `registerDisabledServlets` registered the disabled servlet as an enabled one, its patterns reserved, so the
  engine's `addMapping("*.jsp")` was a conflict; nothing serves a disabled servlet's patterns.
- Status: FIXED on `fix/foy-leftovers-2`. A disabled servlet (`VidocqServletContext.registerDisabledServlet`) still
  lists its patterns and still keeps an application's `addMapping` off them, but no longer keeps the container's own
  registrations off them, for the patterns the container maps them on alone (`*.jsp`, `*.jspx`): the engine serves
  the pages, and another pattern of a disabled servlet stays a conflict for the engine's registration too
  (`PageTakeoverTest.aDisabledServletLeavesTheEngineOnlyThePagePatterns`). Chosen over Tomcat's 503 stand-in for every
  disabled servlet, which would change what its other URLs answer; documented in `migration.adoc`
  (`disabled-servlet-jsp`). A disabled servlet's `@ServletSecurity` or `setServletSecurity` was never applied, so a
  role constraint it declares did not cover the pages the engine now serves on its pattern: BUG-20261211-21.

## BUG-20261210-156 — Where an image keeps no class files, an unrecorded `@ServletSecurity` depends on retained annotations

- Date: 2026-12-11.
- Symptom: for a class of a servlet's chain whose class file cannot be read, Foy takes `@ServletSecurity` from the
  loaded class (BUG-20261203-07). An image that serves no class files and keeps annotations only for the classes its
  configuration names (a GraalVM native image) answers `null` for a class whose annotation it dropped: the servlet was
  served without its constraint, without an error. Read only: Vidocq builds no native image yet.
- Repro: `ServletSecurityFailClosedTest.withoutClassBytesInAnImageThatMayDropAnnotationsAnUnrecordedServletIsRefused`
  (`foy-core`): a servlet without readable bytes and without a visible annotation was read as unprotected, without an
  error, in an image that may drop annotations.
- Cause: the reflective fallback cannot tell "no annotation" from "annotation dropped".
- Status: FIXED (fail-closed) on `fix/foy-leftovers-2`. Where the system property `org.graalvm.nativeimage.imagecode`
  is set, the Class-File tier (`ClassFileDescriptorReader.read`) refuses such a servlet with an
  `IllegalArgumentException` (a deployment failure) that says to build it with foy-processor, whose companion records
  the constraint, or to keep its class file as a resource. A servlet a `WebComponent` provider or a `$$FoyComponent`
  companion describes is kept: its record stands for the build's view. On a JVM nothing changes. Chosen as the least
  breaking fail-closed variant: it can only refuse, and only in an image that does not exist yet.
- Open: in such an image, a CDI client proxy of a servlet bean registered as an instance would be refused (its own
  class has no record; the deployer replaces it with a 500 stand-in) until proxies carry a record of their own.

## BUG-20261210-155 — A class built on the application's own copy of the Servlet API is not checked for `@ServletSecurity`

- Date: 2026-12-11.
- Symptom: `Servlet.class.isAssignableFrom` and `getDeclaredAnnotation(ServletSecurity.class)` compare with Foy's
  `jakarta.servlet` classes. A class built on a second copy of the Servlet API (a WAR that ships it, a layer with its
  own `jakarta.servlet` module) was read as no servlet: its superclasses were not walked, the reflective fallback
  answered `null`, and its descriptor came back without constraint, without an error. Low likelihood: such a class
  cannot be served by Foy and the deployment fails later in most paths.
- Repro: `ServletSecurityFailClosedTest.aClassBuiltOnAnotherCopyOfTheServletApiIsRefused` (`foy-core`, a second copy
  of the API jar in a loader of its own): `ClassFileDescriptorReader.read` and `WebComponentRegistry.lookup` answered
  a descriptor without security.
- Cause: no check that a component's Servlet types are the container's.
- Status: FIXED on `fix/foy-leftovers-2`. `ClassFileDescriptorReader.requireContainerServletApi`, called by the reader,
  by every tier of `WebComponentRegistry` and by the completion of a build-time record, walks the class's superclasses
  and interfaces: a type named like one of the container's Servlet types (`Servlet`, `GenericServlet`, `HttpServlet`,
  `Filter`, `GenericFilter`, `HttpFilter`, `ServletContainerInitializer`, the seven listener interfaces) that is another
  class fails with an `IllegalArgumentException` naming the class and the loader of that copy (a deployment failure).

## BUG-20261210-154 — Dev mode: a class file compiled in place can drop a `@ServletSecurity` still in force

- Date: 2026-12-11.
- Symptom: dev mode compiles in place, so the class file a loader serves may already be the next version of a class
  that still runs. The reader's stale-bytes check compares the class name and the enum constants only: a
  `@ServletSecurity` removed (or weakened) on disk was dropped while the loaded class that declares it served.
- Repro: `ServletSecurityFailClosedTest.aConstraintRemovedOnDiskWhileItsClassRunsStaysInForce` (`foy-core`): a class
  loaded with `@ServletSecurity(rolesAllowed = "admin")` from a directory, whose class file no longer has it (or allows
  another role), was read without constraint (or with the other role), itself and through a subclass.
- Cause: the bytes alone decide; nothing in a class file ties it to the class a loader defined.
- Status: FIXED on `fix/foy-leftovers-2`. For a class whose code source is a directory (`file:` ending with `/`), the
  `@ServletSecurity` the loaded class declares (`LoadedServletSecurity`, the documented reflective fallback) wins over
  the bytes'; without one, the bytes' applies (a constraint added on disk applies early, as before). A class from a jar
  is read from its bytes alone, without reflection.
- Open: a `$$FoyComponent` companion that dev mode recompiled with a weaker constraint than the running class's is
  kept: a record's constraint is not compared with the loaded class.

## BUG-20261210-153 — An application subclass that is no bean takes the annotations of its bean superclass

- Date: 2026-12-11.
- Symptom: since BUG-20261210-113, `CdiComponentFactory.componentClass` describes a servlet instance by the nearest
  class, from its class up, that has a bean of its own. An application subclass of a servlet bean that is no bean
  (`@Vetoed`, outside a bean archive), registered as an instance, took the bean class's `@MultipartConfig`: multipart
  parsing was on where the subclass declares none. Not a weakening of security: `@ServletSecurity` is inherited
  anyway.
- Repro: `MultipartConfigThroughCdiTest.anApplicationSubclassThatIsNoBeanKeepsItsOwnConfiguration` (`foy-cdi-vauban`,
  real Vauban): the subclass read its parts (`200`) instead of failing `getParts()` (`500`);
  `CdiComponentFactoryTest.theAdapterOfTheContainerTellsAProxyFromAnApplicationSubclass` (`foy-core`).
- Cause: no container-neutral mark tells a generated proxy from an application subclass.
- Status: FIXED on `fix/foy-leftovers-2`. New default method `CdiContextListeners.componentClass(BeanManager, Class)`
  (`foy-api`, empty by default: no SPI break): the adapter of the container names the class an instance stands for.
  Vauban's (`VaubanCdiContextListeners`) answers the bean class of a client proxy (`ClientProxyClass.beanClassOf`,
  Vauban's API for this) or of an intercepted subclass (`<Bean>$$Intercepted`, `InterceptedShape.SUBCLASS_SUFFIX`, a
  public constant of `vauban-core`), and the class itself otherwise. `FoyChappeBoot` gives the adapters to
  `CdiComponentFactory`, which asks them first.
- Open: under another CDI container (no adapter answers), the walk to the nearest bean class stays, with this limit.

## BUG-20261210-152 — A component whose descriptor names a class of the wrong type is dropped silently

- Date: 2026-12-11.
- Symptom: `AnnotatedComponents.fromDescriptors` left out, with no log, a class described as a servlet, filter or
  listener that is no `Servlet`, no `Filter` or no `EventListener`; an `EventListener` of no Servlet listener interface
  was registered and never called. The reader of class bytes and foy-processor already refuse such a misuse of
  `@WebServlet`, `@WebFilter` or `@WebListener`, but a `WebComponent` provider, or a `$$FoyComponent` companion
  generated before the class changed, describes it unchecked: its URLs fell to another servlet, a listener that sets
  up security never ran.
- Repro: `DescriptorMergerTest.fromDescriptorsRefusesAComponentOfTheWrongType` (`foy-core`): nothing was thrown.
- Cause: `addServlet`, `addFilter` and `addListener` of `AnnotatedComponents` returned quietly.
- Status: FIXED on `fix/foy-leftovers-2`. Such a class fails with an `IllegalArgumentException` that names it and
  suggests a stale build-time record (a deployment failure), for a listener when it implements none of the seven
  Servlet listener interfaces (`ClassFileDescriptorReader.isServletListener`). Chosen over a warning for every kind,
  as the reader does.
- Open: under a CDI container other than Vauban (no `CdiWebComponents` index), Foy finds the annotated components
  among the `Servlet`, `Filter` and `EventListener` beans only: an annotated class of none of these types is not seen
  there (foy-processor reports it at compile time).

## BUG-20261210-151 — `addMapping` cannot take `*.jsp` or `*.jspx` from the page engine

- Date: 2026-12-11.
- Symptom: with a page engine, the container registers its `jsp` servlet on `*.jsp` and `*.jspx` before the
  initializers run. An application servlet, declared (`getServletRegistration(name).addMapping`) or added in code,
  that mapped one of them got it back as a conflict and nothing changed: the engine kept serving the pages the
  application meant to take, a guard that refuses them for instance. A `web.xml` mapping already won, and Tomcat and
  Jetty let `addMapping` replace a mapping of their default descriptor.
- Repro: `JspEngineLifecycleTest.anApplicationMappingInCodeTakesTheEnginesPatterns` (`foy-core`): `addMapping("*.jsp")`
  answered `[*.jsp]`, and `/page.jsp` reached the engine.
- Cause: `VidocqServletContext.isUrlPatternMappedElsewhere` counted the container's registration as any other.
- Status: FIXED on `fix/foy-leftovers-2`. The engine's registration is marked as the container's
  (`markContainerServlet`): its patterns are no conflict, and an application `addMapping` takes them from it (its
  `getMappings()` drops them). A pattern another application servlet holds stays a conflict. The `jsp-property-group`
  patterns still go to the engine first (Pages 4.0 section 3.3). Without an engine nothing changes (BUG-20261210-115).
  A review of that change found two ways it served a page unprotected, both fixed on the same branch
  (`PageTakeoverTest`, `foy-core`). A `ServletSecurityElement` set on the `jsp` registration covers only the patterns
  it holds at the end, so a take after it served `/admin.jsp` without the constraint (200 where it was 401): the
  engine's registration keeps its patterns while it carries one (`yieldsTo`), and one set after a take still covers
  the patterns given up (`patternsUnderServletSecurity`). A disabled servlet that took `*.jsp` in code left it to the
  default servlet, which sent the page as its source: a disabled servlet takes nothing from the engine.
  Also in this round: `WEBSOCKET.md` now says which idle timeout `anIdleConnectionOutlivesChappesIdleTimeout` covers
  (the server's HTTP one, not Chappe's WebSocket bound).

## BUG-20261210-115 — Without a page engine, a page of the application is sent as its source

- Date: 2026-12-10.
- Symptom: with no page engine, nothing mapped `*.jsp` or `*.jspx`, and neither the container's default servlet nor
  the resource lookup keeps pages out: a page in the root of the application, `/admin.jsp` say, was sent as its raw
  source (`200`), outside any constraint set on its `<jsp-file>` servlet's pattern. Scriptlets, credentials and
  internal paths it holds were disclosed.
- Repro: `PageSourceWithoutEngineTest.aPageIsNeverSentAsItsSourceWithoutEngine` (`foy-core`): `/admin.jsp` and
  `/doc.jspx` answered `200` with their source. `aConstraintOnAPageStillAppliesWithoutEngine` pins that a descriptor
  constraint on a page's URL applies.
- Cause: `WebAppDeployer` registered the `jsp` servlet only with an engine.
- Status: FIXED on `fix/foy-servlet-leftovers`. Without an engine, `WebAppDeployer.appendNoPageEngine` maps a
  `NoPageEngineServlet`, which answers 500 (`sendError`, no exception, so a request for a page logs nothing), on
  `*.jsp`, `*.jspx` and the `jsp-property-group` patterns that no application servlet maps, as Jetty's `NoJspServlet`
  does. Like the container default servlet it is no registration: the name `jsp` and those patterns stay free for an
  application that brings its own JSP servlet (`JspEngineLifecycleTest.withoutAnEngineTheJspNameAndPatternsStayFree`).
  The descriptor's constraints
  cover its URLs. With an engine nothing changes.

## BUG-20261210-114 — A servlet instance that is an interface proxy is deployed without its target's constraint, silently

- Date: 2026-12-10.
- Symptom: a `java.lang.reflect.Proxy` that implements `Servlet`, registered with `addServlet(String, Servlet)`, shows
  none of the annotations of the object behind it: that object's `@ServletSecurity` and `@MultipartConfig` did not
  apply, and nothing said so. The limit was documented in BUG-20261203-07.
- Repro: `ProxiedServletDescriptorTest.anInterfaceProxyWithoutAConstraintIsReported` (`foy-core`): an interface proxy
  of a servlet whose class denies every request answered `200`, with no warning.
- Cause: `WebAppDeployer` describes the instance's class; a JDK proxy class carries no annotation, and its target is
  known only to its `InvocationHandler`.
- Status: FIXED (reported) on `fix/foy-servlet-leftovers`. No container can read the target of an arbitrary interface
  proxy, so Foy cannot apply its constraint: such a servlet without `setServletSecurity` is now reported at deployment
  with a `WARNING` that names it and says to give it its constraint with `setServletSecurity` (and its multipart
  configuration with `setMultipartConfig`). It is still served under the descriptor's `<security-constraint>`s alone:
  refusing it, or denying every request, would break a proxy that wraps an unprotected servlet. A proxy given
  `setServletSecurity` but no `setMultipartConfig` is not reported: its `getParts()` fails closed
  (`IllegalStateException`); the usage page says so. The class is recognised by its superclass's name,
  so the deployer uses no reflection API. A CDI client proxy that is a subclass is described by its bean class
  (BUG-20261210-113).
- Open: an interface proxy keeps no constraint of its own; the warning is the only protection.

## BUG-20261210-113 — A servlet registered as a proxy loses its class's `@MultipartConfig`

- Date: 2026-12-10.
- Symptom: with CDI, a servlet bean of a normal scope registered with `addServlet(String, Class)`, by name, or as an
  instance from `createServlet` or from an injection point is a client proxy, a generated subclass. Its
  `@MultipartConfig` (not `@Inherited`) was read from the proxy class, which declares none: `getParts()` threw
  `IllegalStateException` (500) instead of reading the parts within the bean class's limits. `@ServletSecurity` was
  kept, as it is read along the superclasses (BUG-20261203-07).
- Repro: `ProxiedServletDescriptorTest.theMultipartConfigOfTheClassBehindAProxyApplies` (`foy-core`, a factory that
  creates a subclass) and `MultipartConfigThroughCdiTest` (`foy-cdi-vauban`, real Vauban client proxies, created,
  injected and registered by class): every upload answered 500.
- Cause: `WebAppDeployer.dynamicServlet` described `instance.getClass()`, even for a servlet registered by its class.
- Status: FIXED on `fix/foy-servlet-leftovers`. A dynamic servlet's constraint and multipart configuration are those
  its instance's class declares, else those of the class it stands for: the registered class, else the class
  `ComponentFactory.componentClass` names. Each annotation is taken on its own. `CdiComponentFactory` answers the
  nearest class, from the instance's class up, that has beans of its own, one or several, which a container-generated
  proxy or intercepted subclass does not: the walk stops at a class with two beans
  (`theWalkStopsAtAClassWithBeansOfItsOwnEvenAmbiguous`), whose own annotations a class above would otherwise
  replace. A class that declares its own `@MultipartConfig` keeps it
  (`aMultipartConfigTheInstancesClassDeclaresWins`).
- Open: no container-neutral mark tells a generated proxy from an application subclass that is not a bean (Vauban's
  `ClientProxyClass` is out of reach of `foy-core`), so such a subclass, of a bean class, registered as an instance,
  takes the bean class's `@MultipartConfig` when it declares none (FIXED on Vauban by BUG-20261210-153). A Vauban proxy that does not extend its bean class (a final bean class, or
  one past a final method) is not described by it; such a proxy cannot be cast to the bean class, so `createServlet`
  never returns one.

## BUG-20261210-112 — A `<jsp-file>` or `addJspFile` servlet without a page engine is dropped with its constraint

- Date: 2026-12-10.
- Symptom: without a page engine, a servlet of a `<jsp-file>` declaration or of `ServletContext.addJspFile` was left
  out silently: its URLs fell to another servlet (the one mapped on `/`, or the container's default servlet), and the
  constraint `setServletSecurity` gave it was dropped. A declared one had no registration at all
  (`getServletRegistration` answered `null`).
- Repro: `PageWithoutEngineTest` (`foy-core`): the declared page and a page added in code answered the `/` servlet
  (`200`), a page added with a denying `setServletSecurity` answered `200`, and the declared page had no registration.
- Cause: `WebAppDeployer.instantiateStatic` skipped a `jsp-file` without engine; `dynamicServlet` returned `null` for
  an `addJspFile` registration without a class.
- Status: FIXED on `fix/foy-servlet-leftovers`. Such a servlet is kept, registered (`getClassName()` answers `null`),
  with its patterns and its constraint, and served by a stand-in (`InitFailureServlet`) that answers 500, as a
  dynamic servlet that cannot be created does (BUG-20261204-11), after one `WARNING` that names the servlet and the
  page. The deployment still succeeds. With an engine nothing changes (the TCK runs with Ibarra).

## BUG-20261210-111 — A `javax.servlet` listener in `web.xml` is registered and never called

- Date: 2026-12-10.
- Symptom: a `web.xml` `<listener>` whose class implements a `javax.servlet` listener interface (left over from a
  migration) passed the type check, since those interfaces extend `java.util.EventListener`, and was registered with
  no warning; Foy never called it, so what it sets up silently did not happen.
- Repro: `DescriptorMergerTest.aListenerOfNoServletListenerInterfaceFailsTheDeployment` (`foy-core`): an
  `EventListener` of no Servlet listener interface was merged without error.
- Cause: `DescriptorMerger.mergeListeners` checked `EventListener` only. `@WebListener` (`ClassFileDescriptorReader`)
  and `addListener` already required a Servlet listener interface.
- Status: FIXED on `fix/foy-servlet-leftovers`. Such a listener fails the deployment with a `ServletException` that
  names it and suggests a `javax.servlet` leftover, as a `web.xml` component of the wrong type does
  (BUG-20261204-11). The interfaces are the seven a `@WebListener` class must implement
  (`ClassFileDescriptorReader.isServletListener`). Chosen over a warning: a listener that sets up security must not
  be skipped while the application serves. A `web.xml` listener implementing only another `jakarta.servlet` listener
  interface (`HttpSessionBindingListener`, `AsyncListener`, ...), never called either, now fails as well, where Tomcat
  and Jetty create it and ignore it: such a WAR deploys there and not on Foy. A listener a page engine declares in a
  TLD (`JspEngine.Application.listeners()`) is held to the same interfaces: `WebAppDeployer.deploy` throws an
  `IllegalStateException` that names it
  (`JspEngineLifecycleTest.aTldListenerOfNoServletListenerInterfaceFailsTheDeployment`).

## BUG-20261210-54 — `encodeURL("?a=b")` gives a URL a browser resolves to the parent directory

- Date: 2026-12-10.
- Symptom: with URL tracking and no session cookie, `encodeURL("?a=b")` on a request to `/ctx/s/page` gave
  `;jsessionid=<id>?a=b`. `?a=b` alone leads to `/ctx/s/page?a=b`, but the encoded URL has a path, `;jsessionid=<id>`,
  which a browser resolves against the base directory: `/ctx/s/;jsessionid=<id>?a=b`, another resource of the
  application (or none). A link or a form action written that way lost its target for a client without cookies.
- Repro: `SessionCoreTest.encodeUrlOfAQueryAloneKeepsTheRequestsPath` (`foy-core`) failed with
  `;jsessionid=<id>?a=b`.
- Cause: the id was always inserted at the end of the URL's path, even an empty one.
- Status: FIXED on `fix/foy-servlet-limits`. A URL whose path is empty takes the last segment of the request URI,
  without its path parameters (a `;jsessionid` the client sent), before the id: `page;jsessionid=<id>?a=b`. A segment
  holding a `:` starts with `./`, so that it is not read as a scheme
  (`encodeUrlOfAQueryAloneUnderASegmentWithAColonKeepsItRelative`). When no URL with the id leads back to the same
  path, the URL is returned unchanged, without the id, as Tomcat does: a request URI that ends with `/` (an empty last
  segment) and the context root requested without its slash (`/ctx`, where `ctx;jsessionid=<id>` names
  `/ctx;jsessionid=<id>`) (`HttpServletResponseImplTest.aQueryAloneNamesTheRequestsLastSegmentOrStaysUnchanged`).
- Open: the request URI's other path parameters on that segment are dropped from the encoded URL (the servlet path
  ignores them).

## BUG-20261210-53 — A mapping added in code to a declared servlet is reported but never routed

- Date: 2026-12-10.
- Symptom: `getServletRegistration(name).addMapping(...)` on a servlet of `web.xml` or `@WebServlet`, called by an
  initializer or a context listener, was accepted and reported (`getMappings`), but `WebAppDeployer` routed the
  model's patterns only: the URL answered as if the mapping did not exist (another servlet, or 404), and the servlet's
  constraints (`@ServletSecurity`, `setServletSecurity`) did not cover it. The conflict check of `addMapping` read the
  descriptor's patterns and the dynamic servlets only: two declared servlets could both take the same pattern in code,
  and a dynamic servlet could take one a declared servlet had taken.
- Repro: `DeclaredServletMappingTest` (`foy-core`): `aMappingAddedInCodeToADeclaredServletIsRouted` (404),
  `aPatternAnotherDeclaredServletTookInCodeIsAConflict` (no conflict reported) and
  `theDeclaredServletsConstraintCoversTheMappingAddedInCode` (404, not 403) failed.
- Cause: the declared servlet's registration was exposed for the API, not for routing (as the filters' before
  BUG-20261210-16); `VidocqServletContext.isUrlPatternMappedElsewhere` skipped the declared registrations.
- Status: FIXED on `fix/foy-servlet-limits`. Once the initializers and the context listeners ran, the patterns a
  declared servlet's registration gained join its patterns, after the model's (`WebAppDeployer.withMappingsAddedInCode`),
  for the dispatcher and for the constraints. A pattern any other registration holds, declared or dynamic, is a
  conflict: `addMapping` returns it and changes nothing (Servlet 6.1, `ServletRegistration.addMapping`). Changes after
  the deployer read the registrations stay refused (BUG-20261210-16). The class's `@ServletSecurity` covers an added
  pattern as `setServletSecurity` does (`theAnnotationOfTheDeclaredServletsClassCoversTheMappingAddedInCode`).
  `addMapping` with no pattern, a `null` array or a `null` pattern throws `IllegalArgumentException` (Servlet 6.1); an
  empty array used to be accepted as a no-op, and a `null` failed with a `NullPointerException`.

## BUG-20261210-52 — WebSocket: an idle timeout the application sets is bounded by Chappe's own 60 seconds

- Date: 2026-12-10.
- Symptom: Chappe's WebSocket connection has its own idle bound (`WebSocket.idleTimeout`, 60 s by default, a peer
  that answers its pings kept open), and Foy's session timer is independent of it. `Session.setMaxIdleTimeout` and
  `setDefaultMaxSessionIdleTimeout` changed only Foy's timer: a peer that answers no ping was cut by Chappe after
  60 s even under a ten-minute timeout, and `setMaxIdleTimeout(0)` (no timeout, Jakarta WebSocket API) still left
  Chappe's 60 s in force.
- Repro: `TransportIdleTimeoutTest` (`foy-websocket`): the transport never received the timeout the application set,
  before or after the open, on the session or on the container; `WebSocketTakeoverCallbackErrorTest`
  (`foy-core`): `anIdleTimeoutGivenToThePeerReachesTheTransport` holds the bridge to Chappe's socket.
- Cause: the SPI had no way to give the transport an idle bound (`WebSocketPeer` had `maxMessageSize` only).
- Status: FIXED on `fix/foy-servlet-limits`. New `WebSocketPeer.idleTimeout(Duration)`, a default method that does
  nothing (no SPI break); Foy's takeover forwards it to Chappe's `WebSocket.idleTimeout`, ignoring a socket without
  one. A timeout the application sets, on the session or as the container's default, goes to the transport at the
  open and at each change, under the lock of the message limits, as twice the sum of the timeout and the time since
  the session's last frame, and 10 s (`FoySession.transportIdleTimeout`; `Duration.ZERO`, no bound, for `0` or less).
  Foy's timer counts a new timeout from the call; Chappe counts from its own last activity, which is no earlier than
  the last frame Foy saw, and pings at half its bound. So Chappe's ping comes at least 5 s after Foy's deadline, and
  its bound expires later still, also for a timeout set from another thread on a session already quiet
  (`aTimeoutSetOnAQuietSessionWidensTheTransportsBoundByTheQuietTime`; `SessionTimer.sinceLastFrameNanos`, which a
  timeout set again does not restart). A timeout the application sets still sends no ping
  (`SessionEndToEndTest.aVanishedPeerIsCutByTheIdleTimeout` saw Chappe's ping before Foy's Close when the bound was
  the timeout itself), and Chappe's bound is a backstop. After later frames, the bound Chappe keeps is the one of the
  last call, never shorter than twice the timeout and 10 s. The
  container's own default (two minutes, or the context parameter `io.vidocq.foy.websocket.idle-timeout`, `0`
  included) leaves Chappe its 60 s, within which Chappe's pings keep a live peer open.
- Open: a peer that answers pings still holds its connection for as long as it likes under the container's default
  (BUG-20261210-11): that needs a connection cap in Chappe, not part of this fix.

## BUG-20261210-51 — `getContentLengthLong()` throws on a Content-Length that is not one number

- Date: 2026-12-10.
- Symptom: `HttpServletRequestImpl.getContentLengthLong()` returned `Long.parseLong` of the header, so a value that is
  not one decimal number threw `NumberFormatException` out of `getContentLength()`, `getContentLengthLong()`, and the
  form and multipart reads that call them (`getParameter`, `getParts`). Chappe refuses such values (a list such as
  `5, 5`, a sign, leading zeros: BUG-20261209-121), but another transport or a request wrapper may pass them. A sign
  (`+5`, `-3`) was read as a number: `-3` came back as a length of `-3`.
- Repro: `ContentLengthTest` (`foy-core`): `5, 5`, `5,6`, `abc`, `0x10`, an empty value and values past
  `Long.MAX_VALUE` threw; `+5` gave `5` and `-3` gave `-3`.
- Cause: `Long.parseLong` on the raw header value.
- Status: FIXED on `fix/foy-servlet-limits`. The header, without surrounding whitespace, must be one non-negative
  decimal number that fits a `long` (RFC 9110 section 8.6); anything else answers `-1`, the Servlet API's "length not
  known", and the reads then bound the body by their own limits. `getContentLength()` answers `-1` likewise.

## BUG-20261210-12 — WebSocket: the asynchronous send queue of a session has no bound

- Date: 2026-12-10.
- Symptom: every `getAsyncRemote()` send went into an unbounded `ConcurrentLinkedQueue` drained by one thread that a
  peer slows by not reading. The default send timeout is `0`, and with a timeout only the send being written had a
  deadline. An endpoint that broadcasts or pushes through the async remote let a peer that reads slowly enough to
  dodge Chappe's per-write `writeTimeout` grow the heap without limit (10,000 sends of 4 KiB to a peer holding its
  writes were all accepted, none failed, 42 MiB retained). When a send timeout expired,
  the close it started waited for Chappe's write lock while the remote still accepted and queued sends.
- Repro: `AsyncSendQueueTest` (`foy-websocket`): with the bound disabled,
  `aSendBeyondTheMostQueuedSendsFailsWhatWaitsAndClosesTheSession` and `aSendBeyondTheMostQueuedBytesFails` saw the
  extra send never complete; without the expiry change, `aSendTimeoutFailsWhatWaitsBeforeTheCloseGetsThrough` saw the
  waiting send still pending while the close was held.
- Cause: no bound on the queue; the expiry left the remote open until the session's close completed.
- Status: FIXED on `fix/foy-servlet-misc`. At most 10,000 sends and 16 MiB (a character of text counting as one
  byte) wait behind the one being written (`SessionLimits`; context parameters
  `io.vidocq.foy.websocket.max-queued-sends` and `io.vidocq.foy.websocket.max-queued-bytes`, `0` or less for no
  limit; a value that is not a number stops the deployment). A send beyond them fails with an `IOException`, the sends
  that wait fail with it, every later one fails at once, and the session closes with 1001 `send queue full` on a
  thread of its own (`onClose`: 1006). A send is always accepted when nothing waits, whatever its size. An expired
  send timeout marks the remote closed and fails the sends that wait before it starts the close.
- Open: the expired send's write itself still holds Chappe's write lock until Chappe's `writeTimeout`: the SPI has no
  way to abort the transport (a `WebSocketPeer.abort()` would need Chappe). A queued send whose own deadline passed
  while the send ahead of it has none (a send timeout set between two sends) is failed only when it is written or
  the session closes.

## BUG-20261210-11 — WebSocket: an upgraded connection has no idle bound by default

- Date: 2026-12-10.
- Symptom: `FoyServerContainer.maxSessionIdleTimeout` defaulted to `0` and nothing set it, the runtime included.
  Chappe bounds the reads inside a message (its BUG-20261203-20) but not the wait between two messages, and has no
  connection limit. A client that completed a handshake on an endpoint reachable without authentication (no `Origin`
  passes the origin policy) and then stayed silent held a socket and a thread for ever; many such clients exhaust the
  file descriptors. Plain HTTP connections are bounded by Chappe's `idleTimeout`.
- Repro: `SessionTimerTest.noIdleTimeoutByDefault` asserted the `0` default (now
  `theDefaultIdleTimeoutIsTheContainersKeptAliveOne`). Kept tests: `KeepAliveTest` (`foy-websocket`): a silent peer
  is pinged, then closed with 1001 `idle timeout`; a peer that answers every ping, or sends anything, stays open for
  several timeouts, and the pong of the container's ping reaches no pong handler; a timeout the application sets
  (`setMaxIdleTimeout`, `setDefaultMaxSessionIdleTimeout`) sends no ping; the init parameter.
  `SessionEndToEndTest.theDefaultIdleTimeoutKeepsALiveClientOpen` (the JDK client answers the pings over a real
  Chappe) and `theDefaultIdleTimeoutClosesASilentClient` (a raw socket that never answers).
- Cause: the default followed the API's `0` to keep an idle Vaadin page connected, and nothing else bounded the wait.
- Status: FIXED on `fix/foy-servlet-misc`. The container's default idle timeout is two minutes
  (`SessionLimits.DEFAULTS`, since BUG-20261210-12), set by the context parameter
  `io.vidocq.foy.websocket.idle-timeout` (milliseconds; `0` or less for none; a value that is not a number stops the
  deployment). Within that default only, a session quiet for half of it is pinged (application data
  `io.vidocq.foy.keep-alive`, on a thread of its own, not counted as activity), and closed at its end when the peer
  sent nothing since: a browser answers pings by itself, so an idle page stays open. A timeout the application sets is
  the API's plain one, with no ping. Visible: `getMaxIdleTimeout()` / `getDefaultMaxSessionIdleTimeout()` answer
  `120000` instead of `0`; a client that answers no ping is cut after two minutes of silence.
- Open: a client that answers the pings (any WebSocket library does) still holds its connection as long as it likes;
  that needs a connection limit in Chappe (not changed here: Chappe is outside this fix). Vidocq has no configuration
  key for the new context parameter yet. An outgoing message does not count as activity, and the ping waits behind
  the write in progress: when writing to a slow client takes more than half the timeout (60 s by default) and the
  client sends nothing meanwhile, the ping goes out too late for its pong, and a slow but healthy client is closed as
  idle.

## BUG-20261210-15 — WebSocket: the session URI is built from the raw request target, not the matched path

- Date: 2026-12-10.
- Symptom: `HandshakeRequestImpl.requestUriOf` concatenated `request.getRequestURI()` (raw: dot segments, path
  parameters) into the URI of `HandshakeRequest.getRequestURI()` and `Session.getRequestURI()`, while the endpoint
  match and the security constraints use the canonical path. `/ctx/push/admin;x=1/../chat` was matched and
  authorized as `/push/chat`, and its URI path read `/ctx/push/admin;x=1/../chat`. No code of the repository routes or
  authorizes on that URI; a framework that does (Atmosphere derives its path info from it) would see another path
  than the one authorized. `RequestPaths.canonicalize` also accepted a raw `#` (Chappe refuses it in a request line,
  `RequestTargets`, so it was not reachable over the wire).
- Repro: `HandshakeRequestImplTest.theRequestUriIsBuiltFromTheMatchedPath` and
  `theMatchedPathIsPercentEncodedForTheUri` (`foy-websocket`) failed with the raw target in the URI;
  `HandshakeEndToEndTest.theSessionUriCarriesTheMatchedPathNotTheRawTarget` holds it end to end;
  `RequestPathsTest.rejectsInvalidPaths` (`/a#/../b`, `/a#`) gave `/b` and `/a#`.
- Cause: the URI used the raw target; the method's own Javadoc required the matched path for `Host` only.
- Status: FIXED on `fix/foy-servlet-misc`. The URI path is the context path, the servlet path and the path info,
  percent-encoded as UTF-8 (only the unreserved characters, `/`, `:`, `@` and the sub-delimiters other than `;` stay as
  they are), then the query string as received. A plain target reads as before; escapes may change form (`%2B` reads
  `+`). `RequestPaths.canonicalize` refuses a raw `#` (400), as defence in depth.

## BUG-20261210-16 — A mapping added in code to a declared filter is recorded but never routed

- Date: 2026-12-10.
- Symptom: `getFilterRegistration(name)` returns the registration of a filter declared in `web.xml` or by
  `@WebFilter`; it accepts `addMappingForUrlPatterns` / `addMappingForServletNames` and reports the mapping, but
  `WebAppDeployer` built the chain from the model's mappings only and skipped the declared names among the dynamic
  registrations. A security filter mapped that way never ran, with no warning.
- Repro: `DynamicFilterOrderTest` (`foy-core`): `aUrlMappingAddedInCodeToADeclaredFilterIsRouted` (an initializer maps
  the declared filter to `/t`) gave an empty trace, the filter never ran;
  `mappingsAddedInCodeToADeclaredFilterHonourIsMatchAfter` likewise.
- Cause: `buildFilterMappings` reads the model only; the static registration was exposed for the API, not for routing.
- Status: FIXED on `fix/foy-servlet-misc`. `DynamicFilterRegistration.markDeclaredMappings` marks the model's
  mappings once the deployer copied them into the registration; what is added after (`addedMappings`) joins the
  dynamic mappings with the declared filter's instance, before or after the declared ones as `isMatchAfter` says
  (`aDeclaredMappingIsRoutedOnceWhenCodeAddsAnother` keeps the declared mapping routed once). Once the deployer read
  the registrations (after the initializers and the `contextInitialized` listeners, before any servlet `init()`),
  they are frozen: `addMapping`, `addMappingForUrlPatterns`, `addMappingForServletNames`, `addServlet` and
  `addFilter` throw `IllegalStateException`, as after the initialization of the context, where they were accepted,
  reported and never routed (`aChangeAfterTheDeployerReadTheRegistrationsIsRefused`: a load-on-startup servlet's
  `init()`). Tomcat refuses them the same way.
- Open (read, not run): a mapping added in code to a declared servlet
  (`getServletRegistration(name).addMapping`) by an initializer or a listener is reported, while the dispatcher routes
  the model's patterns only (`WebAppDeployer.ServletUnit.patterns`): those URLs answer as if the mapping did not exist
  (another servlet, or 404). Not changed here; fixed since as BUG-20261210-53.

## BUG-20261210-13 — `encodeURL` appends the session id to URLs that a browser resolves elsewhere

- Date: 2026-12-10.
- Symptom: `HttpServletResponseImpl.targetsThisApplication` treated any string that does not start with `//`, `/` or
  a strict scheme as relative to the application, without parsing it, and compared an absolute path with the context
  path before removing its dot segments. With URL tracking (the default) and no session cookie,
  `encodeURL`/`encodeRedirectURL` gave `;jsessionid=<id>` to `" https://evil.example/"`, `"\\evil.example/"`,
  `"ht\ttps://evil.example/"` (a browser strips the space and the tab and reads `\` as `/`), `"../../other-app/x"`,
  `"/ctx/../other-app/x"` and `"/ctx/%2E%2e/other-app/x"`. Reach: an application that passes a URL an attacker
  influences to `encodeURL` and writes the result itself (the container's `sendRedirect` percent-encodes the space,
  tab and backslash).
- Repro: `SessionCoreTest.encodeUrlLeavesAUrlThatResolvesOutsideTheApplicationUnchanged` (`foy-core`) failed on the
  first of these URLs.
- Cause: a relative reference was never resolved, and no path was normalised.
- Status: FIXED on `fix/foy-servlet-misc`. A URL with whitespace, a control character or a backslash, or that does
  not parse as a `URI`, is returned unchanged. A relative reference is resolved against the request URI; the path,
  without its path parameters and its dot segments (plain or `%2e`), must lie under the context path, and must not
  climb above the root. An absolute URL still needs the request's scheme, host and port (Tomcat's `isEncodeable`).
  Only the part before the first `?` or `#` is parsed: the query and the fragment do not change where the URL leads,
  and `URI` refuses characters a browser sends there as they are (`page?q=a|b`, `/ctx/x?f={"a":1}` kept no session
  id).
- Open: the context path is compared as `getContextPath()` gives it, decoded, with the raw path of the URL: under a
  context path holding a space or a non-ASCII character, `encodeURL` leaves the application's own URLs unchanged
  (a client without cookies then loses its session; no id leaks elsewhere).

## BUG-20261210-14 — A namespace-prefixed `web.xml` loses its security constraints without an error

- Date: 2026-12-10.
- Symptom: `WebXmlParser` parses without namespace awareness and matched the top-level elements by local name, but
  the nested lookups (`childrenByTag`, `firstChild`, `firstText`) compared the qualified tag name. In a descriptor
  whose elements carry a prefix (`<j:web-app xmlns:j="https://jakarta.ee/xml/ns/jakartaee">`), a
  `<j:security-constraint>` on `/admin/*` (role `admin`) was kept with no collection and no role, so it protected
  nothing, and nothing was logged; servlet names, classes, mappings and parameters were lost the same way.
- Repro: `WebXmlParserPrefixTest` (`foy-core`): `aPrefixedSecurityConstraintKeepsItsCollectionAndRoles` gave
  `collections=[]`, `prefixedServletsMappingsAndParametersAreRead` an empty context parameter map.
- Cause: `childrenByTag` compared `getTagName()`, the qualified name, where the top level compared `localName`.
- Status: FIXED on `fix/foy-servlet-misc`. Every nested lookup matches the local name. A `<security-constraint>` with
  no `<web-resource-collection>` now fails the descriptor (`invalid web.xml: ...`): every version requires one. So
  does a collection with no `<url-pattern>` in a descriptor of Servlet 2.4 or later, whose schema requires one: such
  a constraint protects nothing (`aSecurityConstraintWithoutACollectionFailsTheDescriptor`,
  `aCollectionWithoutAUrlPatternFailsTheDescriptor`). Before, it was accepted and ignored. The DTD of Servlet 2.2 and
  2.3 allows a collection without a pattern: there it is skipped with a warning, and so is a constraint left with no
  collection (`aServlet23CollectionWithoutAUrlPatternIsSkipped`).

## BUG-20261209-128 — `OPTIONS *` reaches the application's `/` servlet past security constraints and filters

- Date: 2026-12-09.
- Symptom: `ChappeServletBridge.resolve` kept the asterisk-form target `*` unchanged, `admitted()` returned `true` for
  it before `WebSecurity.admit`, and the dispatcher mapped it to the servlet of `/`, the application's own included;
  a filter mapped to `/*` does not match `*`. With a constraint on `/*` (role `admin`) and a refusing filter on `/*`,
  `GET /x` was 401 while `OPTIONS *` ran the application's `/` servlet and answered 200 with its body, in a root
  context and in `/ctx` alike. Reach: only when the Foy handler is the Chappe server's handler itself (a standalone
  `FoyChappeBoot` server, `foy-zap-target`); a Chappe `Router` never routes `*` to a mount. Chappe already refuses `*`
  with any other method on the wire (`RequestTargets`, BUG-20261205-86), but the bridge dispatched `GET *`, `POST *`
  and the rest the same way when a transport handed them over.
- Repro: `AsteriskFormTargetTest` (`foy-core`): `optionsAsteriskIsAnsweredByTheContainerWithoutAnyApplicationCode`
  (root and `/ctx`) failed with the `/` servlet's body and no `Allow`, and
  `theHandlerRefusesTheAsteriskForAnyOtherMethodBeforeAnyApplicationCode` with 200 for `GET *` given to the handler;
  `optionsAsteriskOverHttp2IsAnsweredByTheContainerWithoutAnyApplicationCode` (`:path *`) failed with a HEADERS frame
  that did not end the stream (the `/` servlet's body followed). The `foy-core` tests now read `io.vidocq.chappe.http`
  (surefire `--add-reads`) for its HPACK decoder.
- Cause: `*` was treated as a path to dispatch, exempt from the security check.
- Status: FIXED on `fix/foy-asterisk-target`. The bridge answers `*` before any listener, filter, servlet, error page
  or constraint: `OPTIONS *` gets 200, `Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS` (a fixed list, Tomcat's, whatever
  the application serves) and no body;
  any other method a plain 400, as Chappe answers it. `admitted()` exempts no path any more, and `serves()` claims
  `*` (the bridge answers it). `RequestPathCanonicalisationTest.optionsAsteriskIsNotRefused` now expects that
  `Allow`.

## BUG-20261206-110 — No limit on live HTTP sessions: every anonymous GET of a FORM-protected URL keeps one

- Date: 2026-12-06.
- Symptom: `SessionManager.createNew` stored every new session in `InMemorySessionStore` with no limit on their
  number, and `FormAuthenticator.challenge` calls `getSession(true)` for every anonymous `GET`/`HEAD` of a protected
  URL, saving the request URI and query (up to Chappe's header limit, 8 KiB by default) as a note. A client that
  sends no cookie made the server keep one session per request for the whole timeout (30 minutes by default, for
  ever with a timeout of 0 or less). Any endpoint that calls `getSession()` for anonymous clients does the same.
  Measured on this branch's base (heap used after GC, 10,000 sessions each): about 576 bytes per session for a
  challenge with an empty query, about 4.7 KiB with a query of 4,000 characters; over HTTP/2 a few bytes on the wire
  keep one.
- Repro: a throwaway `SessionFloodReproTest` (`foy-core`, not kept): 20,000 cookie-less `GET`s of a FORM-protected
  URL left 20,000 live sessions. Kept tests: `SessionLimitTest` (`foy-core`) and
  `FormAuthenticationEndToEndTest.anonymousChallengesCannotGrowTheSessionsBeyondTheLimit`,
  `aChallengeAtTheLimitWithNothingToEvictIsServiceUnavailable`,
  `aServletAskingForASessionAtTheLimitEndsTheLeastRecentlyUsedAnonymousOne`,
  `anonymousClientsThatJoinTheirSessionStillMakeRoomButNeverTheLoggedInUser`,
  `aTargetTooLongToSaveCreatesNoSessionAndTheLoginLandsOnTheRoot`; `RequestAuthenticationEndToEndTest`
  (`aLoginTheRuntimeRemembersInTheSessionIsKeptBeforeTheRedirectIsFollowed`,
  `aSessionWhoseRequestEndedAuthenticatedIsKeptUntilTheLogout`); `MechanismRequestAuthenticationTest`
  (`kerckhoffs-foy`).
- Cause: no count limit on sessions, and a saved FORM target bounded only by the request line.
- Status: FIXED on `fix/foy-session-limit`. `RequestLimits.maxActiveSessions` (default 10,000; `-1` lifts it;
  `FoyChappeBoot.Builder.maxActiveSessions`, Vidocq key `vidocq.servlet.max-active-sessions`) bounds the live
  sessions, counted on creation and import, uncounted on invalidation, unchanged by an id change. At the limit, a
  creation first ends the oldest idle session that holds no login (`HttpSessionImpl.LOGIN_NOTE`) and either holds no
  attribute or was never joined by its client (`isNew()`), with the listeners of an expiry; the candidates are kept
  in creation order, and the reaper forgets those that can no longer make room (the follow-up below adds a second
  choice). Without one, `getSession(true)` throws `TooManySessionsException`, an `IllegalStateException`, which answers
  503 when uncaught; a WARNING at most once a minute says when the limit makes sessions end, and when it refuses. A
  request's own new session is created in use (`SessionManager.createForRequest`), so no concurrent creation ends it
  before the request returns. `FormAuthenticator` saves no target longer than 4,096 characters, and creates no
  session for it (the login lands on the context root). Choices: Tomcat's `maxActiveSessions` refuses every new
  session at the limit, which lets a cookie-less flood lock out every new visitor and login for a whole timeout;
  Undertow's `maxSessions` ends the least recently used session whatever it holds, which lets the flood log users
  out. Here the flood first replaces sessions like its own, then anonymous sessions, never a logged-in one. A short timeout for a session made by a FORM challenge was
  not added: the limit already bounds those sessions, and a short timeout would lose the target of a user slow to
  type, flood or not.
- Follow-up (review of the first fix, same branch):
  - A `sessionCreated` listener that threw left its session stored, counted and in use for good (never expiring,
    never ending to make room): a few failures locked every new client out until the restart. `SessionManager` now
    ends the session (its access, then an invalidation with `sessionDestroyed`) before the exception goes on.
    `ListenerRegistry.fireSessionCreated`/`fireSessionDestroyed` still stop at the first listener that throws; that
    predates this fix and is left as it is.
  - Two requests per session locked new clients out: an anonymous session its client joined while it holds an
    attribute never made room, and Kerckhoffs' FORM mechanism stores the page it saves for every anonymous caller of a
    protected `GET` as an attribute (so does any `@SessionScoped` bean). The policy now has a second choice: without
    a session that holds nothing or that no client joined, the least recently used idle session that holds no login
    makes room, attributes included (a global use sequence orders them; one scan of the store collects the 64 least
    recently used, and a scan that found none is not repeated until a session becomes a second choice: created or
    imported idle, or its access or id change ended, or it logged out, while it holds no login and no request uses
    it; the requests of logged-in users never cause a scan). Refused only when every session is in use or holds a
    login.
  - A login is now neutral to the mechanism: `HttpSessionImpl.holdsLogin()` is the container's FORM identity note, or
    `AUTHENTICATED_NOTE`, set when a request that used the session ends authenticated (any mechanism, the
    `RequestAuthentication` hook included) or when the hook's new `RequestAuthentication.holdsLogin(HttpSession)`
    (default `false`) answers `true`. `kerckhoffs-foy`'s `MechanismRequestAuthentication` answers it for the session
    attributes of the FORM mechanisms and `@AutoApplySession`, which covers the window between a Jakarta Security
    FORM login (a redirect, not an authenticated request) and the redirect that follows it. `logout()` removes both
    notes. A login an application keeps in an attribute of its own, in a session no request ran authenticated in yet,
    is not seen: that session makes room as an anonymous one.
  - The scan of the first choices gave up after 64 candidates, so 64 sessions that could no longer make room hid any
    behind them; it now drops those for good and goes on, and caps only the candidates in use it puts back (64).
  - Invalidated sessions stayed among the candidates until the reaper ran (up to a minute): the candidates are now
    pruned once every `maxActiveSessions` creations too, so they never hold much more than the live sessions.
    Removing each at its invalidation would cost a scan of the queue per invalidation.
  - Second review: every ended access woke the scan, so a busy server paid a scan of every session per refused
    creation as soon as one logged-in request ended between two (measured: about 176 us at a limit of 10,000, 2.7 ms
    at 100,000, against a few us quiet). Only a session that becomes a second choice wakes it now
    (`HttpSessionImpl.signalIfSecondChoice`), and removing a login note by `removeNote` wakes it as `forgetLogin`
    does. `endSessionAccess` ends the accesses in a `finally`, after marking the login.
- Open: with a `SessionStore` that does not list its sessions (`SessionStore.sessions()` answers an empty list by
  default), there is no second choice and the first fix's refusal applies. One account holder can lock every new
  session out for a whole session timeout: 10,000 cookie-less logins make 10,000 sessions that hold a login and never
  make room, at the cost of one password check each (an open sign-up makes the account free). New clients then get
  503; the users already in keep working. Mitigations: a rate limit on the login in front of the server (per client
  address, per account), a shorter session timeout; a cap of sessions per principal is not implemented.

## BUG-20261206-108 — No limit on the number of request parameters: a 2 MiB form holds about 28 times its size

- Date: 2026-12-06.
- Symptom: `HttpServletRequestImpl.decodeInto` split the query string and the urlencoded body on `&` with no cap on
  the number of pairs; each distinct name cost a `String`, a map entry and a list sized for ten values.
  `RequestLimits` bounded the body size (2 MiB), not the count. A 2,097,138-byte body of 245,361 distinct names,
  read with `getParameterMap()`, retained about 57 MiB after GC while the request held it (measured on that 2 MiB
  form); about 18 such requests in parallel fill a 1 GiB heap. FORM login reads `j_username` before any
  authentication, so no application code is needed where FORM is configured.
- Repro: `RequestParameterCountTest` (`foy-core`): with `maxParameterCount` 3, a query string plus a form body of
  four values, or a query string of four, gave every parameter. `MultipartParametersTest.multipartFieldsCountAgainstMaxParameterCount`
  and `fieldsMergedByGetPartsCountAgainstMaxParameterCount`: the same with multipart fields.
  `FormAuthenticationEndToEndTest.aLoginFormAboveTheParameterLimitIsABadRequest`: a login form of 1,001 parameters
  was validated and logged in (302); `aServletThatReadsTooManyParametersAnswersABadRequest`: a servlet reading a
  form of 1,001 parameters answered 200.
- Cause: no count limit, and a parse that split the whole text into an array of pairs before looking at any.
- Status: FIXED on `fix/foy-request-parameter-limit`. `RequestLimits.maxParameterCount` (default 1,000, the default
  of Tomcat's `maxParameterCount` and Jetty's `maxFormKeys`; `-1` lifts it; `FoyChappeBoot.Builder.maxParameterCount`)
  bounds the values of the query string, the form body and the multipart fields together (file parts do not
  count, `maxMultipartParts` bounds them). The parser walks the text one pair at a time and counts each named pair
  before it copies the name and the value, so it stops at the first pair over the limit; value lists start with
  room for one. Beyond the limit the first `getParameter*` call throws `TooManyParametersException`, an
  `IllegalStateException`, and the source that went over is dropped whole: over in the body, later calls see the
  query string only (as for a body above `maxFormBodySize`); over in the query string alone, later calls see no
  parameter and the body is left unread. Uncaught on a synchronous dispatch, FORM login included, it answers 400.
  `RequestLimits` keeps its four-argument constructor (default count) for existing callers.
- Follow-up (review of the first fix): the query string of a dispatch (`DispatchParameters`) was still split
  without the count. An application that caught the first refusal and then forwarded or included to
  `"/x?" + request.getQueryString()`, or called the zero-argument `AsyncContext.dispatch()` (the original URI),
  got back in the target every parameter the request had refused (1,500 names of a query string). Repro:
  `DispatcherSemanticsTest.aForwardCannotBringBackAQueryStringTheRequestRefused` and the three tests after it. A
  dispatch query string now goes through the same parser, counted on its own: over the limit alone, the
  target's first `getParameter*` call throws `TooManyParametersException` and the target then sees the caller's
  parameters alone. A first version counted it after the caller's values, which counted the client's query
  string twice on a zero-argument `AsyncContext.dispatch()` or a forward to `"?" + getQueryString()`: 600
  parameters, accepted by the request, were refused (400) after the dispatch
  (`aForwardWithTheClientsOwnQueryStringIsNotCountedTwice`, `aZeroArgumentAsyncDispatchIsNotCountedTwice`).
  Counted alone, the merged view holds at most twice the limit. Also, the Vidocq runtime could not change any of
  the request limits: the Servlet extension now reads `vidocq.servlet.max-parameter-count`, `max-form-body-size`,
  `max-chunked-request-body-size`, `max-multipart-parts` and `max-multipart-part-header-size`
  (`FoyExtensionTest.theRequestLimitsComeFromTheConfiguration`), and declares them, so the key audit does not
  report them as read by nothing (`ServletSettingsTest.theRequestLimitKeysAreNotReportedAsReadByNothing`).
- Note: fields that `getParts()` merges into parameters read before it (a multipart `PUT`) and that go over the
  limit stay out of the parameters without an exception, as fields above `maxFormBodySize` do in that case.

## BUG-20261206-106 — A session id change sends the new id to the other requests in flight on the old id

- Date: 2026-12-06.
- Symptom: `changeSessionId` re-keys the same `HttpSessionImpl` in place, and every request that names a valid
  session binds it when it arrives (section 7.6 access). At the end of each request the bridge sent `Set-Cookie`
  with the session's current id whenever it differed from the id the request sent, and `encodeURL` encoded the
  session's current id. A request still in flight on the pre-login id when the user logged in on another request
  therefore received the new, authenticated id, in its cookie or in its URLs, and could keep using the
  authenticated session (`getSession` returned it). With a planted pre-login id (URL tracking is on by default, or
  an injected cookie) and any request held open on it (a slow endpoint, a trickled body), the attacker got the
  session the login had just rotated: the session fixation defence of the login was void.
- Repro: `SessionCoreTest` (`foy-core`), `aRequestInFlightOnTheOldIdIsNotSentTheNewId` and the three tests after
  it: a request on the old id, held in a servlet, released after another request called `changeSessionId()`,
  answered `Set-Cookie: JSESSIONID=<new id>`, rewrote its URLs with the new id and got the session from
  `getSession(false)`. `FormAuthenticationEndToEndTest.aRequestHeldOnThePreLoginIdGetsNeitherTheNewIdNorTheSession`:
  the same across a FORM login.
- Cause: the cookie and URL rules compared the session's current id with the id the request sent, so they could
  not tell the request that changed the id from one that merely shared the session object; and the session bound
  by the container at the start of a request stayed reachable under the new id.
- Status: FIXED on `fix/foy-session-rotation`. `HttpServletRequestImpl` records the id it issued (a session it
  created, the new id of a `changeSessionId` it called). The session cookie carries that id only, and only while
  the session is alive under it (`sessionIdToSend`); `encodeURL` encodes the session's id only when it is the id the
  client holds (`clientSessionId`: the issued one, else the one it sent). A session bound by the access at the
  start of the request is handed out by `getSession` only while it keeps the id the request named: after another
  request changed it, `getSession(false)` answers `null` and `getSession(true)` creates a new session, as for an
  id that is no longer valid. A request that already got the session from `getSession` keeps it until it ends, as
  on Tomcat. The FORM mechanism's look-up of the cached identity at the start of the request
  (`WebSecurity.restoreIdentity`) does not hand the session out.
- Follow-up (review of the first fix): a request that had already got the session on the old id could still call
  `changeSessionId()` after another request changed the id, and was then sent the id it made, for the same session
  with its attributes, while the other request's id stopped naming it. Reachable through a login on that request
  (`request.login` once a filter used the session, Kerckhoffs' `AutoApplySessionSupport`, which takes the session at
  the start of every request and changes its id) or an application that changes the id itself. `changeSessionId()`
  now throws `IllegalStateException`, as without a session, unless the session still carries the id this request's
  client holds (the one it sent, or one it issued); the check is made under the session's monitor, with the change
  (`SessionManager.changeSessionId(session, expectedId)`). A login on such a request therefore fails with that
  exception instead of rotating the other client's session. Repro:
  `SessionCoreTest.aRequestThatHeldTheSessionCannotChangeAnIdAnotherRequestChanged`. Also, `getSession` no longer
  hands out a session whose id another request changed between the store look-up and the return
  (`anIdChangedDuringTheLookUpIsNotHandedOut`, with a store that pauses after the look-up).
- Rule: only a request whose client holds the session's current id (it sent it, or this request created the
  session or changed its id) is sent that id, in a cookie or a URL, and may change it. A request on an older id
  never receives a newer one.
- Open: a `RequestAuthentication` hook (Jakarta Security through Kerckhoffs) that calls `getSession` while it
  validates a request hands the session out to that request, which then keeps it across a later id change (as
  Tomcat would); it is not sent the new id and cannot change it again.

## BUG-20261205-87 — A HEAD, 204 or 304 commit ends the exchange while the servlet still runs

- Date: 2026-12-05.
- Symptom: at the first commit of a `HEAD` request, or of a `204`/`304` response, `ChappeServletBridge.commitHead`
  handed Chappe an empty body, so Chappe ended the exchange while the pipeline thread kept running the servlet.
  On HTTP/1.1 Chappe then parsed the next request of the connection into the same `Request`, which
  `HttpServletRequestImpl` reads lazily: the servlet still running read the next request's method, URI and
  headers (behind a proxy that reuses its connections, another user's `Authorization` or `Cookie`). On HTTP/2 the
  stream ended and freed its place among the concurrent streams. The suppressed body dropped every write and never
  failed, even after a stream reset, so a servlet that streams until a write fails (server-sent events, long
  polling, exports) never ended: the pipelines of `HEAD` requests were bounded by no connection or stream limit. The
  same held for a `GET` with `setContentLength(0)` committed by a flush (Chappe reads no body of length 0, over
  either protocol), and on HTTP/1.1 for a `GET` whose servlet closed its committed output and kept running (Chappe
  ends the exchange at the end of the body). Writes past a declared `Content-Length` were dropped without looking
  at the body, so a servlet that kept writing past it never saw a stream reset either.
- Repro: `ExchangeEndsWithPipelineEndToEndTest` (`foy-core`): on HTTP/1.1, `HEAD /commit` (or a `204`/`304`, a
  declared length of 0, or a committed `GET` body closed early), sync or async, pipelined with a `GET /next`
  carrying `Authorization`: the servlet that flushed then read its request saw `GET /next Bearer bob-token`; on
  HTTP/2 the stream's `END_STREAM` came before the servlet returned; after a `RST_STREAM`, a `HEAD` servlet (or one
  writing past a declared length) writing 1 KiB per flush never got a failure in 20 s; over HTTP/1.1, a `HEAD`
  servlet never got one after its client left, before or after the head was written.
- Cause: the exchange ended with the body Chappe was given, not with the pipeline: an empty body for a response
  with no body on the wire, a body of length 0, and on HTTP/1.x a live body that the servlet closed before
  returning.
- Status: FIXED on `fix/foy-early-commit-exchange`.
  - A response with no body on the wire (`HEAD`, `204`, `304`, a declared length of 0) gets a body that carries no
    byte and ends with the pipeline (`finishBody`, `abortBody`). Over HTTP/2 its length is unknown, so Chappe reads
    it to its end and the stream lasts as long as the pipeline; its release (a reset, the end of the connection)
    makes the next write or flush fail with an `IOException`. Over HTTP/1.x it keeps its length
    (`Content-Length: 0` is still sent).
  - Over HTTP/1.x the release of a committed body waits for the end of the pipeline (`ExchangeHold`): Chappe
    neither resets the `Request` nor parses the next request before then. It returns earlier in one case only: a
    live body, for a request without a body, on a connection Chappe closes after the response (HTTP/1.0 without
    `keep-alive`, `Connection: close`). Its client gets the end of the connection at once, as before, and Chappe
    parses no next request, so the `Request` stays as the servlet reads it. A request with a body waits, so its
    client sees the end of the connection only once the servlet returned: the servlet may still read the body, and
    Chappe would drain it and give the connection's buffer back to its pool (Chappe's BUG-20261205-105).
    `ExchangeHoldConnectionReuseTest` pins that reading of the `Connection` header to Chappe's on the wire. While it
    waits, it arms Chappe's disconnect probe (`Request.onDisconnect`): a client that leaves, or that left before the
    head was written, closes the body, so the servlet's next write fails, and the wait goes on. A client that
    half-closed behind pipelined requests gets them served once the wait ended. Chappe now allows the probe to be
    armed from `Body.release()` and stops it once the release returns (`HttpConnection`, `DisconnectProbeTest`;
    Chappe's BUG-20261205-101).
  - A thread of the application may outlive the pipeline: one `AsyncContext.start` ran for a cycle that completed,
    timed out or failed, or a thread of the application's own after `complete()`. Nothing waits for it: when the
    pipeline ends, a request that opened an async cycle swaps Chappe's `Request` for a copy of what it reads of it
    (`HttpServletRequestImpl.keepOwnCopy`, `RequestCopy`), before Chappe may recycle it, so such a thread reads its
    own request while the connection serves the next. A `StampedLock` orders the swap with the reads: a read that
    overlapped it is read again from the copy. The copy costs one `Headers` built from the request's headers, once
    per async request over HTTP/1.x; a read costs three volatile reads and a fence, no lock. The body of the copy is
    the exchange's own, which Chappe detaches once the exchange ended: reading it then fails. A copy that cannot
    be taken leaves an `EndedRequest`, whose reads throw `IllegalStateException`, and the end of the exchange
    never throws, so the head Chappe waits on is still settled (`RequestAfterTheExchangeTest`). Repro:
    `ExchangeEndsWithPipelineEndToEndTest.http11AThreadThatOutlivesItsRequestReadsItsOwnWhileTheNextIsServed` (a
    `HEAD` whose `AsyncContext.start` thread completes and keeps running; an async timeout with a buffered error
    response; the application's own thread after `complete()`, buffered and committed). Before this fix all three
    read `GET /next Bearer bob-token` (the last two since before this bug).
  - Earlier versions of this fix, before any release: the first ended the wait when the probe fired, so a client
    that half-closed behind a pipelined request had that request parsed into the `Request` of the servlet still
    running (it read `GET /next Bearer bob-token`), and a client that simply left had the `Request` reset under it
    (`getMethod()` threw a `NullPointerException`). The second made Chappe close the connection once its probe
    fired, which lost the requests of a client that half-closed after pipelining them, and hid that an async cycle
    ended by a write failure ended the wait while its `AsyncContext.start` thread still read the request. The third
    joined those threads, so a thread that kept running after `complete()` held the keep-alive connection, and its
    pipelined requests, as long as it ran. Repro:
    `ExchangeEndsWithPipelineEndToEndTest.http11AClientThatHalfCloses*` (async variants included) and
    `http11TheRequestOfARunningServletOutlivesItsClient`; for the early return on a request with a body,
    `http1AServletThatReadsItsBodyAfterAnsweringReadsItsOwnClientOnly` (it read another client's response).
  - A write past a declared `Content-Length` fails once the body failed (the reader closed before the end, or the
    body aborted).
  - Open: the probe is Chappe's best effort, plaintext only and refused while the request has a body. Over TLS, or
    for a request with a body (a `204` answering a `POST`), a client that leaves while the servlet still runs is not
    seen: the pipeline keeps its connection (one per connection, the next request waits) until it returns. Over
    HTTP/1.1, a servlet that writes past a declared `Content-Length` sees no client leave either: Chappe waits on
    the body, which writes nothing more to the socket. A request that opened no async cycle keeps no copy: a
    servlet that hands its request to a thread of its own without `startAsync()` (outside the lifetime the Servlet
    specification gives the request object) still reads Chappe's recycled `Request` from that thread once it returned.
    An `EndedRequest` at the end of the pipeline would not do for those requests: Chappe evaluates a response's
    trailer supplier, application code that may read the request, after the pipeline ended, and the only point after
    it and before Chappe recycles the request is the release of the response body, which a buffered response has
    only when it is wrapped (which hides a file body from `sendfile`).

## BUG-20261205-83 — Two end-to-end tests read what the server records after the response, before it records it

- Date: 2026-12-05.
- Symptom: under a parallel build (`-T 4`, the whole reactor with its tests), `DispatcherSemanticsTest.
  responseIsCommittedAndClosedAfterForward` failed once (`expected: <[committed=true]> but was:
  <[committed=true]>`: the list was empty when compared, filled when printed), and `RequestContextClassLoaderTest.
  theRequestRunsWithTheApplicationLoaderAndTheThreadGetsItsOwnBack` once (`requestDestroyed` was `null`). Both pass
  alone, and 20 runs out of 20 with every core busy.
- Repro: a 300 ms pause in the servlet before it records, after its forward, and in the listener's
  `requestDestroyed`: both tests fail every time.
- Cause: in the tests, not in Foy. After a forward the response is committed and closed (Servlet 6.1 section 9.4), and
  `requestDestroyed` runs once the response is complete: the client may read its answer before the server thread
  records what the test asserts. `forwardAttributesDoNotOutliveTheForward` had the same race.
- Status: FIXED on `fix/foy-forward-test-races`: the tests wait, up to 5 s, for what the server records after the
  response (`awaitEvents`, already used by `theApplicationChainIsRestoredAfterAForward`; a latch released by
  `requestDestroyed`).

## BUG-20261204-73 — A chunked multipart body above the default limit answers 500 instead of 413

- Date: 2026-12-04 (Vidocq/vidocq#943).
- Symptom: with the default limits (10 MiB), a `multipart/form-data` body sent chunked and larger than 10 MiB
  answered `500` when the servlet let the failure of `getParts()` out; the same body with a `Content-Length`
  answered `413`, and so did a chunked one under a lower `maxChunkedRequestBodySize`.
- Repro: `ServletMultipartEndToEndTest.aChunkedBodyAboveTheDefaultLimitAnswers413` (`foy-core`).
- Cause: Chappe bounds chunked bodies too, by default at the same 10 MiB, and counts the chunk framing, so its read
  fails before Foy's `BoundedInputStream`. `ChappeServletBridge.bodyTooLarge` recognised Foy's
  `RequestBodyTooLargeException` only, not `io.vidocq.chappe.api.RequestBodyTooLargeException`, and answered the
  generic `500`.
- Status: FIXED on `fix/servlet-websocket-settings`: both exceptions are a body limit, answered with `413`. A servlet
  that catches the exception itself still keeps its own response.

## BUG-20261204-12 — A `%3F` in the request path steers a relative `getRequestDispatcher` past a security constraint

- Date: 2026-12-04.
- Symptom: a front servlet on `/pages/*` forwards to the relative `view`; `/pages/admin` (exact mapping) requires role
  `admin`. `GET /pages/admin` answered `401`, `GET /pages/admin%3F/x` answered `200` with the admin servlet's body.
  The same held for an include, for a relative dispatch from a forward or include target, and after
  `AsyncContext.dispatch()`. Constraints apply to the client's request only (Servlet 6.1 section 13.8), so a
  dispatch that lands elsewhere is never checked.
- Repro: `RelativeDispatchDecodedPathEndToEndTest` (`foy-core`).
- Cause: the request path is decoded once (section 3.5.2), so `%3F` becomes a `?` of its segment. A relative
  dispatcher path (section 9.1) was joined to the parent of that decoded path (`HttpServletRequestImpl`, and
  `DispatchParameters.resolveRelative` for `ForwardedRequest`, `IncludedRequest`, `ErrorDispatchRequest`), then
  handed to `ServletContext.getRequestDispatcher`, which splits at the first `?` to find the dispatch query. The
  client's `?` therefore cut the dispatch path where the client chose: `/pages/admin?/view` resolved to
  `/pages/admin` with the query `/view`.
- Checked: `%23` (`#`) and `%3B` (`;`) decode to characters no dispatch path splits on; `%2F` and `%5C` are refused
  with `400` and `%2E` dot segments are resolved before mapping and constraints (`RequestPaths.canonicalize`).
  `AsyncContext.dispatch()` and welcome files already carried the decoded path apart from the query; error-page
  locations come from the descriptor.
- Status: FIXED on `fix/foy-dispatcher-encoded-query`. `DispatchParameters.relativeDispatcher` resolves every
  relative dispatch: while the parent path holds no `?`, the joined path goes through the same delegation as
  before; otherwise `VidocqServletContext.requestDispatcher(path, query)` takes the joined path whole and the query
  only from the application's own `?`. `/pages/admin%3F/x` now forwards to `/pages/admin?/view` (the front servlet,
  path info `/admin?/view`). `AsyncDispatchRequest` now resolves a relative path against the dispatched path (it used
  the original request's path), and every path, absolute or relative, in the context dispatched to: after
  `AsyncContext.dispatch(ServletContext, String)` an absolute one used to resolve in the original context
  (`CrossContextAsyncDispatchEndToEndTest`). The application-facing contract of
  `getRequestDispatcher` (a decoded path, the first `?` starts the query) is unchanged.
- Ibarra's `PageContext.forward`/`include` (`IbarraPageContext.dispatcher`) joined a relative page path to the
  decoded request path and handed it to `ServletContext.getRequestDispatcher` the same way: fixed as Ibarra's
  BUG-20261210-172, which lets the request resolve such a path.

## BUG-20261204-11 — A filter that cannot start is left out, and the URLs it guards are served without it

- Date: 2026-12-04.
- Symptom: a filter mapped to `/*` whose `init()` throws (a `ServletException` or a runtime exception) was logged
  at WARNING and dropped with every mapping; the deployment completed and an anonymous `GET /data` answered `200`
  with the servlet's body. An authentication, authorization or CSRF filter whose `init()` reaches a key store or an
  identity provider that is down at start thus opened the application. Same family: a `ServletContainerInitializer`
  whose `onStartup` threw a `ServletException` was logged and skipped (a runtime exception already failed the
  deployment), so a security filter or `setServletSecurity` it would have registered was absent; and a filter added
  with `addFilter` whose class was missing, was not a `Filter` or could not be instantiated (a CDI injection failure)
  was skipped with a WARNING. Two more variants: a `web.xml` `<filter>` whose class loads but is not a
  `jakarta.servlet.Filter` (a `javax.servlet` filter left over from a migration) was skipped with its mappings, so
  `GET` answered `200` unguarded (`<servlet>` and `<listener>` were skipped the same way); and a servlet added with
  `addServlet` and given `setServletSecurity`, whose class was missing or not a servlet, or could not be
  instantiated, was skipped and its constraint dropped: with a servlet on `/`, `GET /admin/users` answered `200`
  despite a `DENY`.
- Repro: `WebAppDeployerEndToEndTest` (`foy-core`): `filterWhoseInitThrowsFailsTheDeployment`,
  `runtimeExceptionFromFilterInitFailsTheDeployment`, `initializerServletExceptionFailsTheDeployment`,
  `dynamicFilterThatCannotBeInstantiatedFailsTheDeployment`, `dynamicFilterWithAMissingOrWrongClassFailsTheDeployment`,
  `dynamicServletThatCannotBeInstantiatedKeepsItsConstraintAndAnswers500`; `DescriptorMergerTest`
  (`componentsOfTheWrongTypeFailTheDeployment`); `FoyChappeBootTest` (`filterOfTheWrongTypeFailsTheBuild`,
  `filterWhoseInitThrowsFailsTheBuild`). `runtimeExceptionFromInitIsAnInitFailure` asserted the `200` behind the
  failed filter.
- Cause: `WebAppDeployer.initFilters` caught the failure and removed the filter's mappings; `runInitializers`
  caught `ServletException`; `instantiate` returned `null` for a dynamic filter or servlet, which was then left out,
  and `buildSecurity` reads the constraints of the servlets it deploys only. `DescriptorMerger.loadComponent`
  returned `null` for a `web.xml` class of the wrong type. Documented as intended in `internals.adoc`.
- Status: FIXED on `fix/foy-filter-init-failure`. The filter cases and the initializer fail the deployment with an
  `IllegalStateException` whose cause is the failure, after the usual tear-down (servlets and filters already
  initialised are destroyed, `contextDestroyed` fires if `contextInitialized` did, the context leaves the
  cross-context registry); `FoyChappeBoot.Builder.build()` wraps it in its `ServletException`. A `web.xml`
  servlet, filter or listener of the wrong type fails the merge with a `ServletException`, as a missing class did.
  A dynamic servlet that cannot be used (missing or wrong class, instantiation failure, annotation misuse) is
  replaced by a stub that answers 500 on its patterns and by name, under its `setServletSecurity` constraint, so
  the rest of the application keeps serving as for a servlet whose `init()` fails. Servlet 6.1 section 6.2.1 lets
  the container treat a filter whose `init()` throws as unable to function; Tomcat fails the context start, and
  Jetty by default marks the context unavailable (503). The official Servlet TCK 6.1.0 has no filter whose `init()`
  throws, no initializer that throws, and none of the 614 classes its descriptors name is missing or mistyped.
  Unchanged: a dynamic servlet or filter whose class `ComponentFactory.isVisible` hides (TCK war isolation) is
  ignored, and so is `addJspFile` without a page engine. Migration notes: `migration.adoc#filter-init-failure`,
  `#web-xml-wrong-type`, `#dynamic-servlet-failure`.

## BUG-20261203-07 — A servlet whose superclass carries `@ServletSecurity` is deployed unprotected

- Date: 2026-12-03 (found by a security review).
- Symptom: with `@ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))` on an abstract base servlet and an
  unannotated subclass mapped by `@WebServlet`, `web.xml` or `addServlet`, an anonymous `GET` answered `200`. The
  annotation is `@Inherited` (Servlet 6.1 section 13.4.1).
- Repro: `InheritedServletSecurityEndToEndTest`, `InheritedServletSecurityReaderTest` and
  `CompanionInheritedServletSecurityTest` (`foy-core`), `InheritedServletSecurityGenerationTest` (`foy-processor`),
  `InheritedServletSecurityThroughCdiTest` (`foy-cdi-vauban`, a real Vauban client proxy).
- Cause: both descriptor tiers read only the annotations written on the class itself.
  `ClassFileDescriptorReader` (also behind the reflective tier) read the class's own
  `RuntimeVisibleAnnotations`; `foy-processor` used `getAnnotationMirrors()`, and its companion takes precedence.
  A client proxy or intercepted subclass of an annotated servlet bean, handed to `addServlet`, lost the constraint
  the same way: `WebAppDeployer` describes `instance.getClass()`.
- Status: FIXED on `fix/foy-inherited-servlet-security`. For a servlet, both tiers walk the superclass chain, and the
  nearest declaration replaces any above it. The reader reads each superclass through its own module and loader. For
  a class of that chain whose bytes are unreachable, malformed or stale, it takes `@ServletSecurity` from the loaded
  class (`LoadedServletSecurity`, `getDeclaredAnnotation`, a new documented reflective fallback of the architecture
  rules) instead of dropping it. A `WebComponent` provider or `$$FoyComponent` companion without security, as
  foy-processor 0.5.0 generated for such a subclass, or as generated before the class or a superclass got its
  constraint, is completed at runtime by `WebComponentRegistry` from the loaded class and its superclasses: no
  recompilation is needed to protect it. A provider means "no constraint" with an empty `ServletSecurityElement`.
  Filters, listeners and initializers are not walked. `WebAppDeployer` is unchanged: the walk covers subclass
  proxies. The `web.xml` and `setServletSecurity` precedence is unchanged.
- Still needs recompiling (regenerating the companion): a companion that records a constraint keeps it, so a change
  that alters or removes the annotation it came from, or adds one on a class closer to the servlet (the servlet
  class included), is not seen.
- Limits: an instance that only implements `Servlet` (a proxy of an interface) shows no annotation of the object
  behind it. Where an AOT image serves no class files, the runtime completion depends on retained annotation
  metadata. `@MultipartConfig`, `@DeclareRoles` and `@RunAs` are not `@Inherited`.

## BUG-20261130-13 — The Servlet TCK fails on every class when a part of slf4j 2.0.16 sits in the shared `~/.m2`

- Date: 2026-11-30 (`TCK nightly`, run 6623, job `tck / FOY`, commit `03893f5a7`). The run of the day before (6508,
  `1537e61cc`) was green: 1714 run, 7 skipped.
- Symptom: `Tests run: 292, Failures: 0, Errors: 181, Skipped: 7`. Every class that builds its archive with
  `CommonServlets` fails in `getTestArchive()`: `NoResolvedResultException … Failed to read artifact descriptor for
  org.slf4j:slf4j-simple:jar:2.0.16 … org.slf4j:slf4j-parent:pom:2.0.16 (absent): Could not find artifact`.
- Repro: a local repository for the run, and behind it a shared one that holds only the POMs of `slf4j-api`,
  `slf4j-parent` and `slf4j-bom` 2.0.16:
  `./mvnw -ntp -Dmaven.repo.local=<fresh> -Dmaven.repo.local.tail=<shared>,$HOME/.m2/repository -Ptck,tck-official
  -pl foy-tck test -Dtest='servlet.tck.api.jakarta_servlet.servlet.ServletTests#DoDestroyedTest'` gives the same
  trace. `TckArchiveLibrariesTest` (`foy-tck`, `-Ptck`) reads the two POMs.
- Cause: the TCK resolves `slf4j-simple` with ShrinkWrap Maven Resolver, offline
  (`Maven.configureResolver().workOffline().loadPomFromFile("pom.xml")`, the workdir pom). ShrinkWrap reads one
  local repository, `maven.repo.local`, which Surefire hands to the fork, and knows nothing of
  `maven.repo.local.tail`. Since BUG-20261123-57 the script runs Maven on `.tck-repository` with `~/.m2/repository`
  as the tail: Maven downloads into `.tck-repository` only what the tail lacks. With an empty `~/.m2` (run 6508: `Cache
  not found`) the whole of slf4j 2.0.16 went there, and ShrinkWrap found it. Run 6623 restored the Maven cache
  that the Cassini job of run 6508 had saved under the key the `tck` jobs share; it holds the POMs of `slf4j-api`,
  `slf4j-parent` and `slf4j-bom` 2.0.16 (Cassini's log of run 6508 downloads `slf4j-simple-2.0.16.pom` and the two
  jars, and none of those three). Maven then downloaded only `slf4j-simple` and the `slf4j-api` jar into
  `.tck-repository`, and ShrinkWrap could not read the parent POM. Not a change of the code: the same happens on a
  developer's machine whose `~/.m2` holds a part of slf4j 2.0.16. The replacement of git-commit-id-maven-plugin
  (Vidocq/vidocq#890) is not the cause; it only changed the hash of the POMs, hence the cache key.
- Status: FIXED on `fix/foy-tck-shrinkwrap-repository`. The `tck-official` profile copies every file of that
  resolution into the repository Maven writes (`copy-tck-archive-libraries`, maven-dependency-plugin `copy` into
  `${settings.localRepository}`): the jars and POMs of `slf4j-simple` and `slf4j-api`, the POMs of `slf4j-parent`
  and `slf4j-bom`, wherever Maven found them. A file already there is left alone. Docs: `tck.adoc`,
  `foy-tck/README.md`.
- Verification: the repro red before, green after, also with the whole of slf4j 2.0.16 in the shared repository and
  none in the local one. The full suite in the state of run 6623 (those three POMs in the shared repository): 1714 run,
  0 failures, 0 errors, 7 skipped.
- Other runners: `vidocq-runtime-tck-foy-servlet` runs the same TCK class and is safe as the nightly runs it (one
  repository, no tail), not behind a tail. The Pages and Tags TCKs do not use the resolver; Cassini's workdir pom
  declares no dependency; the OpenID applications of the Security TCK (not run yet) resolve online.

## BUG-20261130-12 — `anErrorFromOnOpenClosesWith1011Reports1006AndLeavesNoOpenSession` fails now and then

- Date: 2026-11-30 (pull request build of Vidocq/vidocq#893, run 6612).
- Symptom: `SessionEndToEndTest.anErrorFromOnOpenClosesWith1011Reports1006AndLeavesNoOpenSession:378`
  `expected: <[]> but was: <[io.vidocq.foy.websocket.FoySession@7ed733b9]>`; the same test passed 8 runs out of 8
  locally on the same commit.
- Repro: not on demand; it depends on the scheduling of the connection thread against the test thread.
- Cause: the test, not Foy. `FoySession.onClose` calls `Endpoint.onClose`, then removes the session from the
  container's open sessions (`container.closed(this)`, in a `finally`). The test read `getOpenSessions()` as soon as
  its `onClose` recorded the close, so it could run between the two.
- Status: FIXED on `fix/websocket-forwarded-view`: the test waits, up to its usual 5 s, for the open sessions to be
  empty.

## BUG-20261129-30 — An open WebSocket reports the proxy, not the client the handshake request named

- Date: 2026-11-29 (the known gap of Vidocq/vidocq#884).
- Symptom: behind a trusted proxy (`vidocq.http.proxy.trusted`), the handshake request of a WebSocket saw the
  client the proxy forwarded (`getRemoteAddr()`, `isSecure()`), but the open connection did not: the
  `jakarta.websocket.endpoint.remoteAddress` user property of a Foy session, and `WebSocketPeer.remoteAddress()` /
  `isSecure()` of a `WebSocketUpgradeHandler`, named the proxy and the plain connection. `Session.isSecure()` and
  `Session.getRequestURI()` already followed the handshake request.
- Repro: `WebSocketTakeoverEndToEndTest.thePeerIsTheClientOfTheRequestTheBridgeReceived` (`foy-core`):
  `expected: <203.0.113.9|0|true> but was: <127.0.0.1|40182|false>`; in the assembled runtime,
  `FoyWebSocketForwardedTest.anOpenSessionSeesTheClientTheTrustedProxySaw` (`vidocq-runtime-it-foy-websocket`):
  `expected: <203.0.113.9|true|wss://shop.example/view> but was: <127.0.0.1|true|wss://shop.example/view>`.
- Cause: `WebSocketTakeover.response` built the `WebSocketUpgrade` without a handshake request, so chappe opened the
  connection on the raw request it parsed, whose remote address and security are those of the TCP connection, and
  not on the request the handlers in front of the bridge (the runtime's `ForwardedRequests`) handed to Foy. A native
  Chappe WebSocket route was not affected: the router passes the request it matched.
- Status: FIXED on `fix/websocket-forwarded-view` (Vidocq/vidocq#884). The bridge hands chappe the request it
  received (`HttpServletRequestImpl.chappeRequest()`), and the connection reports its remote address and security.

## BUG-20261129-01 — `getServerPort()` behind a proxy or a port mapping, an IPv6 `Host`, and a `Host` whose port is none

- Date: 2026-11-29 (found while making the runtime read `Forwarded` and `X-Forwarded-*`, Vidocq/vidocq#884).
- Symptom: three defects of `HttpServletRequestImpl.getServerName()` / `getServerPort()`, which read the `Host`
  header:
  1. `Host: shop.example`, without a port, answered the port of the listener (8080), so `getRequestURL()` and the
     `Location` of `sendRedirect("/x")` named `http://shop.example:8080/...`, a port the client never reached,
     behind a reverse proxy that keeps the `Host` header or a port mapping (`-p 80:8080`);
  2. `Host: [2001:db8::1]:8443` answered the server name `[2001` and failed on the port;
  3. `Host: shop.example:http` (a port that is no number) threw `NumberFormatException` out of
     `getServerPort()`: a `500` for a header any client writes.
  And `getServletConnection().isSecure()` answered `request.isSecure()`, which is no longer the connection's once a
  trusted proxy says the client came over `https`.
- Repro: `ServerNameAndPortTest` (`foy-core`), red before the fix (`expected: <80> but was: <8080>`,
  `expected: <[2001:db8::1]> but was: <[2001>`, `NumberFormat For input string: "http"`,
  `theServletConnectionIsTheOneOfTheLastHop`).
- Cause: the port was cut at the first `':'` and parsed with `Integer.parseInt`; without one, the code fell back to
  `chappe.localAddress().getPort()`. The Servlet Javadoc reads "the part after ':' in the Host header value, if
  any, or the server port where the client connection was accepted on"; a `Host` without a port names the default
  port of the scheme (RFC 9110 section 4.2), which is what Tomcat, Jetty and Undertow answer.
- Status: FIXED on `feat/runtime-forwarded` (Vidocq/vidocq#884). A `Host` without a port is on port 80 or 443 by
  the scheme of the request; the brackets of an IPv6 literal are kept; a port that is none falls back to the port
  of the listener, as a request without `Host` does. `getServletConnection()` reads `Request.tls()`.
  `RequestPathCanonicalisationTest` sent `Host: localhost` to an ephemeral port and expected that port in
  `getRequestURL()`: its raw client now sends `Host: localhost:<port>`, as a real client does.
  Verification: `foy-core` (1510 tests) green; the official Servlet TCK runs in the nightly.

## BUG-20261123-56 — `foy-chappe` requires CDI on the module path, and Foy ships the annotation API

- Date: 2026-11-23 (found by a review of the bricks' scopes against the workspace rule "a brick depends on APIs").
- Symptom: an application that boots Foy with `FoyChappeBoot` and no CDI API (no `beanManager(...)`, which is
  optional) fails to start on the module path with `FindException: Module jakarta.cdi not found, required by
  io.vidocq.foy.chappe`, although the POM of `foy-chappe` leaves the CDI API `provided`. And `foy-api` and `foy-core`
  bring `jakarta.annotation-api` at `compile` scope to every application, a platform API Foy does not implement.
- Repro: `FoyChappeWithoutCdiTest` (`foy-chappe`): resolves the modular entries of the test class path but the CDI
  API in a layer of its own, then deploys a `web.xml` and reads its context parameter. Red before the fix (the
  `FindException` above), green after.
- Cause: `module io.vidocq.foy.chappe` had `requires jakarta.cdi`, where `foy-api` and `foy-core` already had
  `requires static`; `FoyChappeBoot` only touches `BeanManager` when one is given. `foy-api` and `foy-core` declare
  the annotation API without a scope, though they only read it with `requires static`: `foy-core` reads
  `@DeclareRoles` and `@RunAs` by their descriptors, never by their classes, and `foy-api` not at all.
- Status: FIXED in `02412c212`. `requires static jakarta.cdi` in `foy-chappe`; `jakarta.annotation-api` is
  `provided` in `foy-api` and `foy-core`. Downstream nothing relied on Foy for it: the Vidocq Servlet extension, Ibarra,
  Kerckhoffs and the examples get it from `jakarta.enterprise.cdi-api` (a `compile` dependency of the CDI API 4.1).
  Limit: compiled callers link `FoyChappeBoot` without CDI, but `Class.getMethod` on `FoyChappeBoot` or its
  `Builder` loads the types of all their methods and throws `NoClassDefFoundError: BeanManager`; the test links its
  calls with method handles, as compiled code does.
  Verification: the reactor of `foy-api`, `cassini-chappe` and `chappe-cli` with every dependent (`-am -amd`),
  green.

## BUG-20261123-57 — The Servlet TCK script installs the branch into the shared `~/.m2`

- Date: 2026-11-23. The same bug, fixed the same way and recorded in each component's BUG.md, was in the run
  scripts of Peano, Ibarra, Bodoni, Cassini, Champollion (JSON-P, JSON-B, protobuf conformance), Mansart (Data,
  Transactions), Kerckhoffs, Noether (Persistence, Validation), Cervantes, Cyrano, Dirac (and its two jlink smoke
  scripts), Grimm, Heisenberg, Humboldt, Knock, Ravel and the runtime's Security runner
  (`vidocq-runtime-tck-kerckhoffs-security`). `vauban/run-tck.sh` is not affected: it runs `verify -am` and
  installs nothing (left unchanged: a change under `vauban/` goes in a pull request of its own).
- Symptom: `run-official-tck-servlet6.1.sh` ran `./mvnw -ntp install -DskipTests` and the TCK on the default local
  repository, `~/.m2/repository`, which every build and session of the machine shares. A run from a branch replaced
  the published Foy snapshot there: the other builds then resolved the branch's jars (an offline build, a runtime
  that never asked for them), until the next snapshot download.
- Repro: `OfficialTckScriptTest` (`foy-tck`, `-Ptck`): the script, copied next to a `mvnw` that logs its
  arguments, made two Maven calls without `-Dmaven.repo.local`.
- Cause: the script predates the workspace rule "never install into `~/.m2` from a branch build".
- Status: FIXED in `8fc6307a8`. Every Maven call of the script takes
  `-Dmaven.repo.local=<Foy folder>/.tck-repository -Dmaven.repo.local.tail=$HOME/.m2/repository`
  (`TCK_LOCAL_REPOSITORY` moves the first): it installs and resolves there first, and only reads `~/.m2`, where
  the non-public TCK artifacts stay. `.tck-repository/` is git-ignored. Docs: `tck.adoc`, `foy-tck/README.md`.
- Verification: `OfficialTckScriptTest` red (2 failures) before, green after (2 tests).

## BUG-20261118-62 — A servlet of `web.xml` whose class is a bean gets no injection

- Date: 2026-11-18 (found by the Jakarta EE 11 Platform TCK for Persistence on the Vidocq runtime, Foy 412ca8b).
- Symptom: the TCK's `puservlet` vehicle is a servlet `web.xml` declares, with an `@PersistenceUnit
  EntityManagerFactory emf` field; the runner registers every class of the war as a bean. Its tests fail on
  `this.emf` being null. Making the class `@Dependent` changed nothing. An `@WebServlet` with the same field is
  injected.
- Repro: `WebXmlComponentsThroughCdiTest` (`foy-cdi-vauban`): a `@Dependent` servlet with an `@Inject` field,
  declared in `WEB-INF/web.xml`, answered `not injected`.
- Cause: `FoyChappeBoot` creates the annotated components through `BeanManager.getReference` (`WebAppDiscovery`),
  and every other one, those of `web.xml`, those registered by class and the listeners, upgrade handlers and
  components of `create*`, through the `ComponentFactory`, which calls the no-argument constructor. Servlet 6.1
  §15.5 asks a Jakarta EE container to inject them all (§4.4.3.5 for `create*`).
- Status: FIXED on `fix/web-xml-components-through-cdi`. With a `BeanManager`, the factory is a
  `CdiComponentFactory`: a class with exactly one bean of its own (not one of a subclass) is created through
  `getReference`, as an annotated component is, and any other class by the registry factory, as before. A class
  that is no bean stays without injection: in a build-indexed application a component class becomes a bean through
  a bean defining annotation, or through `@WebServlet` and its siblings (`FoyWebExtension`).
- Verification: the repro red before, green after; `CdiComponentFactoryTest` (6); `foy-core`, `foy-chappe`,
  `foy-cdi-vauban` and the architecture tests (1934 tests) green.

## BUG-20261117-01 — A session class without `serialVersionUID` that gains a method drops its session at a swap

- Date: 2026-11-17 (found by the end-to-end replay of the Vidocq dev swap on vaadin-on-vidocq, Foy 18ff8067, Vauban
  0e39add0).
- Symptom: a public method was added to a `@SessionScoped Serializable` bean (`io.vidocq.tools.vaadin.Visits`) and to
  a Vaadin view, neither of which declares a `serialVersionUID`. At the swap the import logged `Importing the HTTP
  sessions dropped 1 session(s) that could not be restored, as new ones start instead; first cause: class
  io.vidocq.tools.vaadin.Visits`, and the user got a new session. Adding a method is the most common reason for a
  swap, so the session handover failed in its main case. The line did not say why either.
- Repro: deterministic. Compile a `Serializable` class without `serialVersionUID`, put an instance in a session,
  export with a loader of that version, then import through a loader of the same class with one public method or
  constructor added (`SessionDefaultSerialVersionUidTest.aClassWithoutSerialVersionUidThatGainsAPublicMethodKeepsItsSession`;
  on Vauban, `CdiSessionSwapTest.aSessionBeanWithoutSerialVersionUidThatGainsAMethodMoves`, which logged
  `first cause: class swap.app.Visits` on main).
- Cause: the JDK computes a class's default `serialVersionUID` from its name, interfaces, fields and non-private
  methods and constructors, so the UID moved (-2180439236505541769 to -3816310884943761011 in the replay) and the
  import's `ObjectInputStream` refused the stream descriptor, although the serialized form (the fields) had not
  changed. The stream descriptor carries the fields, not whether the class declares its UID or a `writeObject`, so
  the import could not tell a harmless change from a breaking one.
- Status: FIXED on `fix/session-default-suid`. Where the stream's UID differs from the local class's, and only there,
  the import reads the class with the local descriptor when neither version declares a `serialVersionUID` or a
  `writeObject`, neither is `Externalizable`, the serializable fields (name, type code, type string, in order), the
  nearest serializable superclass and the interfaces the class itself implements (by name, in declaration order) are
  the same, and both shapes could be read; otherwise the JDK refuses as before. The export follows each class
  descriptor with the class's shape (`SerialShape`, export format version 2; version 1 is refused as unknown). Both
  sides read a shape from the class as it was loaded (`getDeclaredField`/`getDeclaredMethod`, a documented
  reflective fallback), never from the class file its loader serves, which need not be the bytes it defined: a dev
  swap compiles in place and the old layer's loader then serves the new class file
  (`aSerialVersionUidDeclarationRemovedInPlaceDropsTheSession` and `aWriteObjectRemovedInPlaceDropsTheSession` were
  kept, the second with its `writeObject` data unread, when the export read class files), and a loader may define
  other bytes than it serves (`aWriteObjectOfTheLoadedClassDropsTheSessionWhateverItsClassFileSays` read the value
  with the wrong layout and failed on `java.io.EOFException` when the import read class files). A class of the JDK
  is not looked at, and a class whose members cannot be listed (a `LinkageError`) has an unknown shape. The
  interfaces catch two anonymous classes whose numbers swapped: same name, same fields
  (`twoAnonymousClassesWhoseNumbersSwappedDropTheSession` was kept, and read as the other class). The drop line now
  ends with the reason, `first cause: class <name>: <reason>` (texts in `internals.adoc`, "A session class that
  changed"). Verified by `SessionDefaultSerialVersionUidTest` (26 tests: kept, dropped with each reason, unknown
  shapes, unchanged, compiled in place), `SessionTransferTest` (format version 2, version 1 refused, reasons of a
  missing class, of a failing `readObject` with and without a message and of bytes that are no serialization
  stream), the CDI test above, the full build with `-Pquality,errorprone`, and the Servlet 6.1 TCK.

## BUG-20261116-02 — A failing session listener logs the whole session id, which is a credential

- Date: 2026-11-16 (found in review while building the session export of a dev swap, branch
  `feat/session-survives-swap`).
- Symptom: when `sessionDestroyed` or the unbinding of an attribute (`valueUnbound`, `attributeRemoved`) threw during
  an invalidation, `HttpSessionImpl.completeInvalidation` logged a WARNING line that carried the whole session id
  (`sessionDestroyed failed for session <id>`, `unbinding <name> failed for session <id>`). The session was ending,
  so the window was short, but a session id is a credential and a log line never carries a whole one.
- Repro: deterministic. A `HttpSessionListener` whose `sessionDestroyed` throws a `RuntimeException`, then
  `session.invalidate()`: the WARNING line of `io.vidocq.foy.internal.session.HttpSessionImpl` holds the 32 hex
  characters of the id.
- Cause: the two log lines concatenated the field `id`.
- Status: FIXED on `feat/session-survives-swap` (Foy PR 1, "HTTP sessions survive a dev swap"). The lines name the
  session by the first 8 characters of its id (`HttpSessionImpl.idPrefix`), as every log line of the session export
  and import does.

## BUG-20261116-01 — An `Error` thrown by a WebSocket listener's `onClose` escapes into Chappe's connection thread

- Date: 2026-11-16 (a flaky CI test: `WebSocketTakeoverEndToEndTest.anErrorFromOnCloseDoesNotStopTheUndeploy`, PR
  #111, run 888 job 2, line 873: `log.thrown()` was `[]`).
- Symptom: the listener's `onClose` threw an `Error`; nothing was logged through Foy, and Chappe's thread printed
  `Exception in thread "" java.lang.ExceptionInInitializerError: onClose failed` on its uncaught exception
  handler (`WebSocketTakeover.finish` <- `WebSocketTakeover.onClose` <- `WebSocketConnection.notifyClose`). An
  `Error` from `onOpen` escaped the same way (`WebSocketConnection.run` catches `Exception` from `onOpen`).
- Repro: deterministic, `WebSocketTakeoverCallbackErrorTest` (`onClose` through `WebSocketTakeover.onClose` as
  Chappe calls it; `onOpen` through `WebSocketTakeover.onOpen`). Racy: undeploy with an open connection whose peer
  answers the 1001 before the hook delivers `onClose`.
- Cause: `finish` ran `listener.onClose` in a `try`/`finally` with no catch. Delivered by the undeploy's hook, the
  context logged what escaped (`closing an upgraded connection failed`); delivered by Chappe's thread, which
  catches `Exception` only from `onClose`, the `Error` ended on the uncaught handler. The two paths won in turn
  when the client's Close answered the undeploy's 1001.
- Status: fixed by this branch. `finish` catches what `onClose` throws (a `VirtualMachineError` is rethrown) and
  logs it once at WARNING on the `WebSocketTakeover` logger; `destroy()` still runs. `onOpen` logs an `Error` at
  WARNING on the same logger, then hands Chappe an `IOException` carrying it (Chappe logs that at DEBUG only; the
  listener hears no `onError` for the wrapper, the takeover having ended). The frame callbacks and `onError` are
  caught by Chappe (`readLoop` catches `Throwable`, `safeError` logs it and swallows an `onError` failure). The
  end-to-end test captures the takeover's logger, so it passes on either path.
- Seen again in a Foy run of foy#113 (Kerckhoffs JACC slice), green on the rerun: the same race, the same test. Loop check
  2026-11-17 on `8965bf0` (which holds the fix): `WebSocketTakeoverEndToEndTest#anErrorFromOnCloseDoesNotStopTheUndeploy`
  30 runs, 30 green, none failed. A second entry with this id ("is intermittent", foy#115) was folded into this one.

## BUG-20261115-08 — A WebSocket close the container initiates reaches `onClose` with its wire code, not 1006

- Date: 2026-11-15 (the maintainer ruled for Jakarta WebSocket 2.2 section 2.1.5 over the design of record,
  `WEBSOCKET.md` section 5.4 "Close.", which said a local close reports the session's own reason).
- Symptom: `Endpoint.onClose` heard the code of the Close frame the container sent: 1001 for the undeploy, an
  idle timeout or a send timeout, 1009 for a message over the limit, 1011 for a failed `onOpen`. Section 2.1.5
  asks for 1006 (`CLOSED_ABNORMALLY`, never sent on the wire) with a suitable reason whenever the local
  container initiates the close, so the endpoint can tell a remote close from a local one: an endpoint could
  not tell the undeploy's 1001 from a peer that closed with 1001. Worse, a close Chappe initiates on a
  protocol violation of the peer (an invalid UTF-8 text message, closed with 1007) or on an `Error` from a
  message handler (1011) reached `onClose` as 1005 (`NO_STATUS_CODE`), as if the peer had sent a Close with no
  code.
- Repro: deterministic. In `foy-websocket`: `FoySessionTest` (`aMessageOverTheLimitClosesWith1009AndReports1006`,
  the binary one, `anOnOpenThatThrowsReportsThenClosesWith1011AndReports1006`,
  `anOnOpenThatThrowsAnErrorClosesWith1011BeforeItPropagates`), `SessionTimerTest`
  (`theIdleTimeoutClosesWith1001AndReports1006`), `AsyncRemoteTest` (`aSendPastItsTimeoutFailsAndClosesTheSession`) and
  `SessionEndToEndTest` (the undeploy, the undeploy's cut, the idle timeout, a message too big, `onOpen`
  failures, `aProtocolErrorOfThePeerClosesWith1007AndReports1006`, which got `CloseReason[1005]`). In
  `foy-core`, `WebSocketTakeoverEndToEndTest`: 23 tests, among them `aProtocolErrorOfThePeerClosesWith1007AndReports1006`
  and `anErrorFromACallbackClosesWith1011AndReports1006` (1005 to the listener).
- Cause: `FoySession` recorded the Close frame it sent as the reason of `onClose`; the takeover handed its
  listener the undeploy's 1001 and a failed `onOpen`'s 1011, and passed on the 1005 Chappe reports for a close
  it initiated after an `onError`.
- Status: FIXED on `fix/websocket-onclose-1006`. A close the container initiates reaches `onClose` as 1006 with
  a reason naming the cause; the peer still reads the Close frame's own code. `FoySession.closeByContainer`
  sends the frame and records `CloseReason(CLOSED_ABNORMALLY, reason)` for the idle timeout (`idle timeout`),
  the send timeout (`send timeout`), a message too big (`text message of N characters, the maximum is M`, or
  the binary one) and a failed `onOpen` (`onOpen failed`). The takeover's `WebSocketListener.onClose` contract
  follows the same rule: 1006 for the undeploy (`the application is stopping`, also when it cuts the
  connection), a failed `onOpen`, and a close Chappe initiates after an `onError` and reports with a code other
  than 1006 (`protocol error: ` and Chappe's message, or `callback failed: ` and the throwable), every reason
  cut to 123 bytes on a character boundary. Unchanged: a close of the peer gives the peer's code, a
  `Session.close(...)` of the application its own code (the rule names the container), a TCP cut with no close
  first 1006 with no reason, and the side that closed first keeps its reason. Review follow-up, same branch:
  an `onOpen` that failed once the undeploy closed the connection heard `onOpen failed` (an `Error` on the
  Jakarta side, any failure at the SPI level) although the peer read the undeploy's 1001 and the 1011 never
  went out; it now hears the reason of the Close that went out. The undeploy and a failed `onOpen` claim the
  close once (`WebSocketTakeover.firstClose`), every later Close of the takeover repeats the first, and the
  session leaves `onClose` to the transport when the transport's Close went out before an `Error` from
  `onOpen` (`FoySessionTest.anErrorFromOnOpenAfterTheTransportClosedReportsTheTransportsClose`,
  `SessionEndToEndTest.anErrorFromOnOpenDuringTheUndeployReportsTheUndeploysClose`, and in
  `WebSocketTakeoverEndToEndTest` the six tests of a failed `onOpen` during the undeploy). The last window, a
  Close of the peer, or the undeploy's, that goes out between a local close's check and its send, which left the
  local reason in `onClose`, closed on `fix/websocket-close-known-window` with Chappe's companion branch of the
  same name: Chappe's `WebSocket.sendClose` and `WebSocketPeer.close` answer whether the call sent the Close frame,
  and `FoySession` and the undeploy give up their own reason in `onClose` when it answers that another Close
  came first; a close whose write failed keeps its reason unless the peer's Close was read, and one still under
  way keeps it only against a cut (a send or idle timeout held behind a send the peer does not read still
  reports its cause), yielding to the peer's Close or to the undeploy's. `onClose` waits for a close in flight
  to answer, at most 250 ms, and Chappe writes nothing of the application after its Close frame, only its
  automatic Pong of a Ping read before the peer's Close (`FoySessionCloseRaceTest`,
  `WebSocketTakeoverUndeployRaceTest`, Chappe's `WebSocketCloseRaceTest`). Consumers: Vidocq's
  `FoyWebSocketModulePathTest.anApplicationStopClosesTheConnectionWith1001BeforeTheServerStops` asserts
  `onClose` codes `[1001]` and must expect `[1006]`; Atmosphere (Vaadin push) treats 1006 as it treated 1001.

## BUG-20261115-07 — During its undeploy, an application's `getContext` no longer finds its own path

- Date: 2026-11-15 (left as is by the undeploy work of Vidocq/foy#104, BUG-20261115-04).
- Symptom: the undeploy takes the context out of `CrossContextRegistry` at its start (BUG-20261115-04), and
  `VidocqServletContext.getContext` only asked the registry, so a request the undeploy waits for got `null`
  from `getServletContext().getContext("/own")` for its own application. And at any time, `getContext` of a URI
  below an application's own path (`/own/page`) was `null`: the registry matched exact context paths only.
  Checked: with a root application deployed, the undeploying application's path gave `null`, not the root's
  context, since the registry does not match on prefixes. The same exact match made every other application
  findable by its exact context path only (`getContext("/b/x")` in `/a` was `null`), while Servlet 6.1
  section 4.8 matches the URI against the context roots of the container.
- Repro: deterministic, `OwnPathLookupEndToEndTest`, a request held in `/own` while it is undeployed:
  `duringItsUndeployAnApplicationResolvesItsOwnPathToItself` (`none,none,none` for `/own`, `/own/`,
  `/own/page`), `duringItsUndeployItsOwnPathIsNotTheRootApplications` (`none,none` with `/` deployed),
  `aContextDeployedUnderALongerPathStillAnswersForItsUris` (`/own/sub,none,none` for `/own/sub`,
  `/own/sub/page`, `/own/subway` with `/own/sub` deployed). And `GetContextTest`, a table over (root
  deployed, application undeploying, caller, URI) with `/`, `/a`, `/a/sub`, `/b`: 10 of its first 27 rows
  failed, every one a URI under another application's root or under the root application's (`none` where
  `/b`, `/a/sub`, `/a` or `/` was expected).
- Cause: the registry matched exact context paths, and `getContext` made no difference between the
  application's own path and another application's.
- Status: FIXED on `fix/websocket-parked-items`. `getContext` follows one rule whoever asks:
  `CrossContextRegistry.lookup` returns the context whose path is the longest one the URI lies under, on a
  segment boundary, and the root context holds every URI no other context does (section 4.8, as in Tomcat and
  Jetty). The one exception is the undeploy: the application has left the registry, so the other applications
  no longer find it (BUG-20261115-04) and get what remains, the root application or `null`; it still counts as
  deployed for its own lookups, so a URI under its own path resolves to itself unless an application deployed
  under a longer path holds it. Behaviour changes, in the migration notes: another application is found by a
  URI below its path, and with a root application deployed a URI no other application holds returns the root
  application from every caller, where both returned `null`.

## BUG-20261115-06 — A request refused during an undeploy is not told when to retry

- Date: 2026-11-15 (left as is by the undeploy work of Vidocq/foy#104, BUG-20261115-02).
- Symptom: the 503 the bridge answers once an undeploy began (`ChappeServletBridge.plainServiceUnavailable()`)
  carried no `Retry-After` (RFC 9110 section 15.6.4: the server may send one to say how long the service is
  expected to be unavailable), so a client had no hint of when to come back.
- Repro: deterministic, `UndeployRequestsEndToEndTest.aRequestAfterTheUndeployGets503` and
  `aRequestWhileTheUndeployRunsGets503` (`Retry-After` empty where `3` was expected), and
  `WebSocketTakeoverEndToEndTest.aHandshakeOnceTheUndeployBeganGets503` (no `Retry-After` in the head of a
  handshake refused during the undeploy).
- Cause: the refusal was written as a bare 503.
- Status: FIXED on `fix/websocket-parked-items`. Every refusal of an undeploy (a plain request, a WebSocket
  handshake, both through the bridge's one gate) carries `Retry-After` with the undeploy's bound in whole
  seconds, rounded up: `VidocqServletContext.UNDEPLOY_BOUND`, the later of `REQUESTS_GRACE` and
  `UPGRADED_CONNECTIONS_GRACE` (3 s today), by which `destroy()` began. The body stays the container's plain
  text: no error page of the application runs, since none of its filters or servlets may see a new request
  once the undeploy began (Servlet 6.1 section 2.3.4). A cross-context dispatch refused with
  `UnavailableException` (BUG-20261115-04) is unchanged: the caller's application answers it.

## BUG-20261115-05 — The test harness and the tests stop the server before they close the deployment

- Date: 2026-11-15 (left as is by the undeploy work of Vidocq/foy#104, BUG-20261115-01 to -04).
- Symptom: Foy documents the order "close the deployment, then stop the server" (`Deployment`,
  `FoyChappeBoot.Mounted`, getting-started, reference), but `foy-tck`'s `ServletTestHarness.close()` unmounted
  the application, stopped the server it owned, then closed the deployment; so did the tests closing with
  `try (mounted; server)` (the last resource closes first) and the `tearDown`s that stopped the server, then
  closed the deployment. In that order a WebSocket peer gets no Close frame: the server's stop cuts the
  connection before the undeploy sends its 1001.
- Repro: deterministic, `ServletTestHarnessTest.closeSendsAWebSocketPeerItsCloseFrameBeforeTheServerStops`: a
  raw WebSocket through the harness, then `close()`; the peer read the end of the stream (-1) where a Close
  frame (`0x88`) was expected.
- Cause: the harness and the tests were written before the order was documented and kept the old one.
- Status: FIXED on `fix/websocket-parked-items`. `ServletTestHarness.close()` closes the deployment first,
  while the server still serves, then unmounts the application and stops the server it owns; the peer now
  reads the 1001 Close. The tests close the deployment first too: `try (server; mounted)` in
  `FoyChappeBootTest`, `FoyChappeBootResourcesTest`, `FoyChappeBootFragmentsTest` and `FoyWebExtensionTest`, and
  the `tearDown` of the `foy-core` end-to-end tests that deploy an application; the three
  `foy-it-other-containers` tests, which never closed theirs, now close it before the server stops.

## BUG-20261115-04 — A cross-context dispatch reaches an application being undeployed

- Date: 2026-11-15 (found in review of BUG-20261115-02 and -03).
- Symptom: a `forward`, `include` or `AsyncContext.dispatch` from another application into one being
  undeployed skipped both the 503 gate and the count of requests in service. It reached servlets the
  undeploy was destroying, or had destroyed, and the undeploy did not wait for it.
- Repro: deterministic, `UndeployCrossContextEndToEndTest`, two applications with only the caller served:
  - `getContextNoLongerFindsAnApplicationOnceItsUndeployBegan`: `getContext` still found the target while
    its `destroy()` ran (`found`);
  - `aDispatcherObtainedBeforeTheUndeployIsRefused`: a dispatcher obtained before the undeploy forwarded
    to the destroyed servlet after it (events `[service, destroy, service]`, 200);
  - `theUndeployWaitsForACrossContextDispatchInService`: the undeploy returned within 500 ms while a
    forward was held in the target's servlet.
- Cause: the gate and the count sat in the bridge's request pipeline only, which a cross-context dispatch
  does not go through (it enters the target bridge's `invoke`); and the context left the cross-context
  registry at the end of the undeploy, so `getContext` kept finding it until then.
- Status: FIXED on `fix/websocket-shutdown-order`.
  - The undeploy takes the context out of the registry right after `refuseRequests()`: no new
    cross-context dispatcher reaches it. The application's own `getContext` of its path still finds it
    since BUG-20261115-07.
  - `ChappeServletBridge.invoke` treats a dispatch from another application (the request's current
    context is not the bridge's) as a request: `enterRequest()` before, `exitRequest()` after.
  - A refused dispatch throws a temporary `UnavailableException` (Servlet 6.1 section 2.3.3.2). The caller
    can catch it, as it would the exception of a target that threw it (section 9.5); uncaught, Foy answers
    it with 503, the status of a request refused at the door. Foy's stand-in for a servlet whose `init()`
    failed answers with `sendError(503)` instead, but an include ignores `sendError` (section 9.3).
  - Not covered: an async cycle the target starts in a cross-context dispatch outlives the dispatch, and
    is counted in the caller's application, not the target's.

## BUG-20261115-03 — The undeploy destroys filters and servlets under the requests still in service

- Date: 2026-11-15 (found while fixing BUG-20261115-02, checking the other half of Servlet 6.1 section 2.3.4).
- Symptom: `Deployment.close()` called `destroy()` on the filters and servlets at once, while requests were
  still running in their `service` method; Servlet 6.1 section 2.3.4 asks the container to let those finish,
  or to wait up to a server-defined time limit, before `destroy()`.
- Repro: deterministic, `UndeployRequestsEndToEndTest.theUndeployLetsARequestInServiceFinishFirst`: a request
  held in `doGet`, then an undeploy, which returned within 500 ms with `destroy` recorded before the request
  ended; `theUndeployDoesNotWaitForARequestPastItsGrace` found no WARNING for the request it left running.
- Cause: nothing counted the requests in service; the undeploy went straight from the upgraded connections
  to `destroy()`.
- Status: FIXED on `fix/websocket-shutdown-order`. The context counts the requests in service
  (`VidocqServletContext.enterRequest`/`exitRequest`, around the bridge's whole pipeline, asynchronous
  processing included), and the undeploy waits for them after closing the upgraded connections, up to 2 s
  (`REQUESTS_GRACE`, as Tomcat's default `unloadDelay`), with a WARNING for those still running. An
  undeploy started from a request of the same application waits for that request too, up to the grace.
- Review note (round 3): the first fix took the context's lock twice per request. A request now takes no
  lock: an `AtomicInteger` count, incremented before the request reads a `volatile` refused flag, which the
  undeploy sets before it reads the count, so a request is refused or waited for, never neither. The lock
  and its condition serve only the undeploy's wait and the last request's signal once the undeploy began.
  `RequestsInServiceRaceTest` pins the order: 20,000 rounds of a request against an undeploy; with the
  flag read before the increment it saw 48, 72 and 98 requests neither refused nor waited for in 3 runs.
- Review note (round 3): the requests' 2 s and the upgraded connections' 3 s were consecutive, 5 s before
  `destroy()` in the worst case. Both now count from the start of the undeploy, since the requests keep
  running while the connections close: 3 s at most.
  `UndeployRequestsEndToEndTest.aStuckConnectionAndAStuckRequestShareTheUndeploysStart` took 5.006 s
  before, 3.016 s after.

## BUG-20261115-02 — Requests reach the application while and after it is undeployed

- Date: 2026-11-15 (found in review: the documented order, close the deployment then stop the server, opens
  that window).
- Symptom: a request that arrived once `Deployment.close()` had started, or after it returned and before
  the server stopped, reached the application's listeners, filters and servlets, destroyed or being
  destroyed; a WebSocket handshake got its 101. Servlet 6.1 section 2.3.4: once `destroy` was called, the
  container may not route other requests to that servlet.
- Repro: deterministic, `UndeployRequestsEndToEndTest.aRequestAfterTheUndeployGets503` and
  `aRequestWhileTheUndeployRunsGets503` (200 from the servlet, its `doGet` called) and
  `WebSocketTakeoverEndToEndTest.aHandshakeOnceTheUndeployBeganGets503` (101).
- Cause: the bridge served every request it received; nothing told it the application was going away. The
  old documented order (stop the server, then close) hid it, since no request could arrive any more.
- Status: FIXED on `fix/websocket-shutdown-order`. The undeploy's first step makes the context refuse
  requests (`VidocqServletContext.refuseRequests`); from then on the bridge answers `503 Service Unavailable`
  before any listener, filter or servlet. A cross-context dispatch from another application into this one
  does not go through that gate: found in review and fixed under BUG-20261115-04.

## BUG-20261115-01 — A send blocked on a peer that does not read holds an undeploy without limit

- Date: 2026-11-15 (found in review of the BUG-20261114-08 fix, on `fix/websocket-shutdown-order`).
- Symptom: an undeploy never returned while a WebSocket send of the application was blocked on a peer that
  does not read: the undeploy's 1001 Close waited for that send, before the 2 s grace of BUG-20261114-08
  even started.
- Repro: deterministic, `WebSocketTakeoverEndToEndTest.anUndeployDoesNotWaitForASendBlockedOnThePeer`: the
  listener's `onOpen` starts a 32 MiB send on a thread of its own to a raw peer that never reads; once that
  send is parked, the undeploy had not returned after 5 s.
- Cause: chappe sends every frame, the Close included, under the connection's write lock, which it takes with
  `lockInterruptibly` and no time limit; the blocked send holds it for as long as the peer does not read.
  The undeploy hook sent its Close on the undeploy's thread, so it waited for that lock before its grace.
- Status: FIXED on `fix/websocket-shutdown-order` (the Close on its own thread), then on
  `fix/websocket-parked-items` (the cut: `WebSocket.abort()`, CHAPPE-060, Vidocq/chappe#85). The hook sends
  the Close on a virtual thread of its own and waits for it against the same deadline as the rest of the hook
  (2 s in all); past it, the connection is cut: it closes at once, with no Close frame and without the write
  lock. The blocked send then fails with an `IOException` that says the
  connection was cut (chappe's `AsynchronousCloseException` as its cause), the thread of the Close returns
  without sending it, the peer reads the end of the connection, and the takeover still ends with 1001, once,
  with no `onError`, within `WebSocketTakeover.CUT_GRACE` (500 ms) more; an `onOpen` that rethrows the
  `IOException` of a send the cut ended reports the undeploy's 1001 too, with no `onError`, not 1011, while any
  other failure of `onOpen` during the undeploy ends as outside one: `onError` then 1011, or 1011 alone for an
  `IOException` once the undeploy closed the connection (BUG-20261114-07). The hook leaves a failed `onOpen` to
  Chappe's `onError`, which always follows it, and waits for that end with no deadline of its own, within the
  context's 3 s, whether that `onError` takes the lock of the listener's events before the hook or after it
  (`anOnOpenThatFailsOnItsOwnDuringTheUndeployKeepsItsErrorAnd1011`,
  `anOnOpenThatFailsOnItsOwnAfterTheCutKeepsItsErrorAnd1011`,
  `anIoFailureOfOnOpenDuringTheUndeployIsNotReportedAndEndsWith1011`,
  `theUndeployTakingTheLockFirstWaitsPastItsGraceForTheOnErrorOfAFailedOnOpen`,
  `theUndeployWaitsPastItsGraceForAnOnErrorThatHoldsTheLockFirst`). The hook may now
  last `UNDEPLOY_GRACE` plus `CUT_GRACE`, which `WebSocketTakeoverGraceTest` keeps below the context's
  `UPGRADED_CONNECTIONS_GRACE`. Until then the Close went out once that send ended, and
  nothing ended the connection while the peer did not read. Raw upgrades already bounded their close the
  same way (`WebConnectionImpl.CLOSE_WRITE_GRACE`): past it `UpgradedConnection.close()` closes the socket
  without the lock a blocked write holds (over TLS, `SslHandler.close()` skips close_notify after a bounded
  wait), so no thread stays parked there. Tests: `anUndeployDoesNotWaitForASendBlockedOnThePeer` returns after
  the 2 s grace with `[open, close, destroy]` and 1001; `anUndeployCutsAConnectionWhoseCloseASendHoldsBack`
  and `aSendBlockedInOnOpenIsCutAndTheListenerHearsTheUndeploys1001` (foy-core), and
  `SessionEndToEndTest.anUndeployCutsTheSendsBlockedOnAPeerThatDoesNotRead` (foy-websocket, a blocking and an
  asynchronous send of a Jakarta endpoint), were red before the cut: the send stayed blocked. On that path the
  endpoint gets `onClose(1001)` with no Close frame at all, against Jakarta WebSocket 2.2 section 2.1.5 (the
  Close before `onClose`): waiting for the frame would let a peer that does not read hold the undeploy
  without limit.

## BUG-20261114-09 — The stalled-peer upgrade test reads the writer's state twice and can see it running

- Date: 2026-11-14 (found by the Error Prone check of `fix/websocket-shutdown-order`, a full `install` under
  `-Pquality,errorprone`; the branch does not touch the test or the upgrade path).
- Symptom: `ServletUpgradeEndToEndTest.closeReturnsWhileACallbackIsBlockedOnAStalledPeer` failed with
  `the callback never blocked on the write ==> expected: <WAITING> but was: <RUNNABLE>` after 7 ms, far
  from its 10 s deadline.
- Repro: not deterministic. Repeated 3,000 times under load (macOS, 18 cores, 18 busy processes): 3 failures
  (and 1 in 300). The test loops until the writer's state is `WAITING`, then asserts on a second
  `getState()`.
- Cause: the test, not Foy. A stack trace taken right after the loop saw `WAITING` showed the writer parked in
  the socket write (`SocketChannelImpl.implWrite` → `Poller.poll`) in every case; with the stack walk
  between the two reads, the second read saw `RUNNABLE` in 2,352 of 3,000. That park is not final: the
  kernel still moves bytes to the peer's receive buffer, and the poller wakes the writer, which writes more
  and parks again. The loop leaves on the first `WAITING`; the assertion's second read can land in one of
  those wake-ups.
- Status: FIXED on `fix/websocket-shutdown-order`. The loop reads the state once per check and the assertion
  uses that value: the writer was seen blocked on the write, which is what the test needs before `close()`.
  After the fix, under the same load: 0 failures in 3,000.

## BUG-20261114-08 — An undeploy runs a WebSocket's `onClose` and `destroy()` after `contextDestroyed`

- Date: 2026-11-14 (found while fixing BUG-20261114-05: `Deployment` closes upgraded connections first so
  that their handlers end "while the application is intact", which did not hold for WebSockets).
- Symptom: on undeploy, `Endpoint.onClose` and the upgrade handler's `destroy()` ran after the application's
  `ServletContextListener.contextDestroyed`. An `onClose` that uses what the application releases there (a
  context attribute, a resource, in lot 2 a CDI bean of a context Vauban ends there) ran against a stopped
  application.
- Repro: deterministic with a peer that never answers: `SessionEndToEndTest.undeployRunsOnCloseBeforeContextDestroyed`
  (`[contextDestroyed, onClose]`), and at the transport hook `WebSocketTakeoverEndToEndTest.anUndeployEndsTheTakeoverBeforeItReturns`
  and `anUndeployWaitsForAClosingHandshakeUnderWay`: failed in 15 runs of 15 under load. With the JDK
  client, which answers at once, `onClose` still ran after `contextDestroyed` in 988 undeploys of 1,000
  (macOS, 18 cores, 18 busy processes, `-Djdk.virtualThreadScheduler.parallelism=1`).
- Cause: the undeploy hook of `WebSocketTakeover` only sent the 1001 Close and returned. The takeover ended
  (the listener's `onClose`, then `destroy()`) on chappe's connection thread when the closing handshake
  ended: the peer's answer, chappe's close deadline (the read timeout, 30 s by default) or `Server.stop()`
  cutting it. The undeploy meanwhile went on to the filters, the servlets, the sessions and
  `contextDestroyed`. Neither Servlet 6.1 nor Jakarta WebSocket 2.2 orders the two; Jakarta WebSocket 2.2
  section 2.1.5 only asks a local close to send its Close frame before `onClose`, so `onClose` need not
  wait for the peer.
- Status: FIXED on `fix/websocket-shutdown-order`. The undeploy hook sends the Close, then ends the takeover
  on the undeploy's thread (`onClose(1001)`, then `destroy()`) under a lock that every event of the
  transport takes too: the end waits for the event in progress (section 5.1: never two threads at once),
  and no event follows it. A connection whose closing handshake had already begun keeps the code of the
  side that closed first; the undeploy waits for its end. Both waits stop after 2 s, with a WARNING: the
  takeover then ends on chappe's thread as before. After the fix, under the same load: 0 failing runs in
  15, and `onClose(1001)` before `contextDestroyed` in 1,000 undeploys of 1,000. Review, 2026-11-15: the
  undeploy closed its connections one after another, so N stuck ones cost N × 2 s, and an `Error` from
  `onClose` (now on the undeploy's side) stopped the whole undeploy. The connections now close all at once,
  each on a virtual thread of its own, within one 3 s deadline (`VidocqServletContext.UPGRADED_CONNECTIONS_GRACE`),
  and a failure of one, `Error` included, is logged without stopping the rest
  (`UpgradedConnectionsUndeployTest`, `WebSocketTakeoverEndToEndTest.anUndeployWaitsForStuckConnectionsTogether`:
  four stuck connections took 8.0 s before, about 2 s after). Also in review: an interrupt that reached the
  undeploy hook while it waited ended the hook with nothing ending the takeover and nothing logged, the
  connection left marked as closed by the undeploy (`[open]` only). The takeover of a connection the undeploy
  closed now ends at once unless an event runs, with a WARNING, and the thread keeps its interrupt
  (`WebSocketTakeoverEndToEndTest.anInterruptedUndeployHookStillEndsTheTakeover`). Final review, 2026-11-15:
  that interrupt path was removed, with its test. Since the parallel close above, each hook runs on a
  `foy-upgrade-close-N` virtual thread the context starts, and its Close on a `foy-websocket-close` thread;
  nothing interrupts either, so the path only ran in that test, which reached the hook by reflection. An
  interrupt of the undeploy's own thread now only stops the undeploy's wait for its connections: those still
  closing finish on their own virtual threads, and their `onClose` may then come after `contextDestroyed`.
  Also in the final review: on that grace-out path, frames read after an event that outlived the 2 s grace
  still reached the listener after `contextDestroyed`, the takeover ending only on Chappe's `onClose`. Once
  the undeploy closed a connection, `deliver` now hands no frame to the listener and ends the takeover
  with 1001, after the event in progress or instead of the next frame
  (`WebSocketTakeoverEndToEndTest.aFrameAfterTheUndeployGaveUpReachesNoListener`: `[open, text:held,
  text:late]` before, `[open, text:held, close, destroy]` after). Final re-review: that cut-off ended the
  takeover as soon as an event returned or a frame arrived, even before the hook's 1001 Close went out, so
  `onClose` could come before the Close frame on an ordinary path (a send of the endpoint holding the
  Close back for a moment). The connection's thread now ends it only once the hook is past its wait for
  the Close; before that, frames are still dropped and the hook ends it after the Close
  (`onCloseFollowsTheUndeploysCloseFrame`: the connection still open in `onClose` before, closed after).
  And an `onClose` that runs on the connection's thread when the hook's 2 s run out held the events lock:
  the hook logged "a WebSocket event still ran" and the undeploy went on, `contextDestroyed` able to
  overlap that `onClose`. The hook now waits for an end already under way, which the context's 3 s still
  bound (`anUndeployWaitsForAnOnCloseRunningOnTheConnectionsThread`, and
  `anUndeployWaitsForTheOnCloseOfAClosingHandshakeThatEndsLate` for a closing handshake the listener began:
  the hook's WARNING and an undeploy back at 2 s before, no hook WARNING and the context's 3 s after).

## BUG-20261114-07 — A server stop right after an undeploy reports a spurious `onError` before `onClose(1001)`

- Date: 2026-11-14 (found while fixing BUG-20261114-05: 47 undeploys in 1,000 under load).
- Symptom: an undeploy closed a session with 1001; when the server stopped before the peer answered the
  Close, `Endpoint.onError` got a `ClosedByInterruptException` or an `AsynchronousCloseException` just before
  `onClose(1001)`. The error is the server going down, not an error of the session, which the container had
  already closed.
- Repro: deterministic with a peer that never answers, `SessionEndToEndTest.aServerStopAfterAnUndeployIsNoErrorOfTheSession`
  and, at the transport hook, `WebSocketTakeoverEndToEndTest.aServerStopAfterAnUndeployReportsNoError`
  (undeploy, then `Server.stop()`): both failed in 15 runs of 15 under load. With the JDK client, which
  answers, only when the stop wins the race: 69 undeploys in 1,000 (macOS, 18 cores, 18 busy processes,
  `-Djdk.virtualThreadScheduler.parallelism=1`). Since BUG-20261114-08 the undeploy ends the session before
  the stop, so both pass without this fix.
  `WebSocketTakeoverEndToEndTest.aServerStopAfterTheUndeployGaveUpReportsNoError` (the undeploy's grace runs
  out on an event in progress, then the server stops) reproduced it until the final review's frame cut-off
  (BUG-20261114-08's last note), which ends that takeover as soon as the event returns, before the stop's
  failure reaches `onError`. The test that reproduces it now is
  `WebSocketTakeoverEndToEndTest.aServerStopWhileTheUndeployWaitsForItsCloseReportsNoError`: the server stops
  while the undeploy hook waits for a Close that a blocked send holds back (`[open, error, close, destroy]`
  without the fix).
- Cause: `Server.stop()` closes the sockets (step 3: `AsynchronousCloseException` in the read loop) and
  interrupts the connection threads (step 4: `ClosedByInterruptException`). Chappe's read loop reports the
  `IOException` through `WebSocketHandler.onError`, and `WebSocketTakeover.onError` passed every error on to
  the listener, `FoySession`, whose session was not closed yet.
- Status: FIXED on `fix/websocket-shutdown-order`. The takeover, which marks a connection the undeploy closed,
  does not pass on an `IOException` of such a connection (logged at DEBUG); any other error still reaches
  `onError`. After the fix, under the same load: 0 failing runs in 15, 0 `onError` in 1,000 undeploys.

## BUG-20261114-06 — Tests pick a free port, close it, then bind it: another process can take it meanwhile

- Date: 2026-11-14 (found while looping the WebSocket tests of BUG-20261114-05, with other JVMs running on
  the machine).
- Symptom: `VaubanSessionTest` failed in `@BeforeAll` with `Failed to bind to 127.0.0.1:53501`.
- Repro: not deterministic. The tests opened `new ServerSocket(0)`, read its port, closed it, then started a
  Chappe `Server` on that port; a process that binds an ephemeral port in that window takes it first. The
  same pattern was in `WeldServletSessionTest`, `WeldPortabilityTest`, `FoyWebExtensionTest` (four tests),
  `foy-core`'s `TestServerLauncher` and `foy-tck`'s `ServletTestHost`; the last two retried five times,
  which only made the failure rarer.
- Cause: a time-of-check to time-of-use race in the tests. Chappe can bind port 0 itself and report the port
  it got (`Server.port()`), as `foy-websocket`'s `WebSocketTestServer` already does.
- Status: FIXED on `fix/websocket-shutdown-order`. Every one of them binds port 0 and reads `server.port()`
  after `start()`; the retries are gone. No new test: the suites that use them stay green.

## BUG-20261114-05 — An undeploy reports 1006 to `Endpoint.onClose` when the server stops before the peer answers

- Date: 2026-11-14 (CI failure of `SessionEndToEndTest.undeployClosesSessionsWith1001` on a Linux runner,
  `fix/websocket-origin-setting-name`: "expected: <GOING_AWAY> but was: <CLOSED_ABNORMALLY>").
- Symptom: on undeploy, the client received the 1001 Close, but `Endpoint.onClose` got 1006. Even when it
  got 1001, the reason was the peer's echo (empty phrase), not the undeploy's: a peer answering with another
  code made the endpoint report that code. `usage.adoc` and `reference.adoc` promise that an undeploy reports
  its own reason, even when TCP is cut afterwards.
- Repro: intermittent in the original test (macOS, 18 cores: 1 run in 15 of the class, 63 undeploys in 1000
  of a loop of the same scenario, with 18 busy processes and `-Djdk.virtualThreadScheduler.parallelism=1`;
  1 in 300 without load). Deterministic: `SessionEndToEndTest.undeployReports1001WhenTheServerStopsBeforeThePeerAnswers`
  and, for the transport hook, `WebSocketTakeoverEndToEndTest.anUndeployReports1001WhenTheServerStopsBeforeThePeerAnswers`
  (a raw client that never answers, 1006) and `anUndeployReportsItsOwn1001WhateverThePeerAnswers` (a client
  answering 4000).
- Cause: the undeploy closes the connection beneath the Jakarta session. `WebSocketTakeover`'s undeploy hook
  sends the 1001 Close on chappe's socket directly, so `FoySession` never records a local close and passes on
  the code chappe reports when the connection ends: the peer's answer, or 1006 when `WebSocketTestServer.close()`
  (undeploy, then `Server.stop()`) closes the socket before the read loop has read the answer
  (`ClosedByInterruptException` in the read loop). Not test isolation: in 2,300 looped undeploys, `onClose`
  always ran before `server.close()` returned, once.
- Status: FIXED on `fix/websocket-origin-setting-name`. The hook marks a connection still open as closed by
  the undeploy before its Close goes out, and the takeover then reports 1001 and its reason to the listener,
  whatever chappe reports; a connection the peer or the listener closed first keeps their code. The SPI
  `WebSocketListener.onClose` documents it.

## BUG-20261114-04 — The WebSocket origin messages name Foy's init parameter, not the setting the user configured

- Date: 2026-11-14 (found while reviewing the Vidocq runtime wiring of `feat/websocket`).
- Symptom: the 403 WARNING "origin ... is not allowed ... listed in the context init parameter
  io.vidocq.foy.websocket.allowed-origins" and the malformed-entry error "(init parameter
  io.vidocq.foy.websocket.allowed-origins)" send a Vidocq user to an init parameter they never wrote. The
  runtime fills it from its own key `vidocq.websocket.allowed-origins`.
- Repro: `HandshakeEndToEndTest.theRefusalNamesTheSettingTheRuntimeReports` and
  `aMalformedEntryNamesTheSettingTheRuntimeReports`; `OriginPolicyTest` for the policy.
- Cause: `FoyServerContainer.refuseOrigin` and `OriginPolicy.requireOrigin` always used
  `OriginPolicy.INIT_PARAMETER`; the policy knew no other name.
- Status: FIXED on `fix/websocket-origin-setting-name`. A runtime sets the context init parameter
  `io.vidocq.foy.websocket.allowed-origins.setting-name`; the policy keeps it (default: the init parameter)
  and both messages name it. The policy itself is unchanged.

## BUG-20261114-03 — A `Sec-WebSocket-Extensions` offer without a name breaks the handshake

- Date: 2026-11-14 (found while fixing the Error Prone findings of `feat/websocket`).
- Symptom: a client offering `Sec-WebSocket-Extensions: ;` made `HandshakeRequestImpl.requestedExtensions`
  throw `ArrayIndexOutOfBoundsException`, so the handshake failed with an internal error instead of opening.
  An offer such as `; a=b` reached the configurator's `getNegotiatedExtensions` as an extension named `""`.
- Repro: `HandshakeRequestImplTest.anOfferWithoutANameIsIgnored`.
- Cause: the offer was split with `String.split(";")`, which returns an empty array for `;`, and the name
  `parts[0]` was used without checking that it is not blank.
- Status: FIXED on `feat/websocket`. An offer without an extension token is not an offer (RFC 6455
  section 9.1): it is skipped, and the other offers of the header are kept.

## BUG-20261114-02 — A WebSocket endpoint path ending in `/` is refused, so every Vaadin start logs a stack trace

- Date: 2026-11-14 (found by the end-to-end Vaadin run of `feat/websocket`, Atmosphere 3.0.5).
- Symptom: `ServerContainer.addEndpoint` throws `DeploymentException: An endpoint path has no empty
  segment: /VAADIN/push/`. Atmosphere logs a WARN "Duplicate Servlet Mapping Path /VAADIN/push" with the
  stack trace at every start, and `/VAADIN/push/` gets no endpoint. Push still works, because the client
  uses `/VAADIN/push`.
- Repro: `addEndpoint(ServerEndpointConfig.Builder.create(E.class, "/a/b/").build())`. Atmosphere's
  `JSR356AsyncSupport` constructor registers `/VAADIN/push`, `/VAADIN/push/` (on purpose, its comment
  lists "/servletPath/"), then `/VAADIN/push/{path0}` to `/VAADIN/push/{path0}/…/{path4}`.
- Cause: `PathTemplate.parse` refused every empty segment, the trailing one included. Tomcat's
  `UriTemplate` accepts a trailing `/` on a template without variables.
- Status: FIXED on `feat/websocket`. The rule now follows Tomcat's. The leading `/` is skipped, and a
  trailing empty segment is accepted on a template without variables, as a literal empty last segment.
  `/a/b/` therefore matches only `/a/b/`, and `/a/b/{x}` never matches it, since a variable matches one
  non-empty segment. Every other empty segment (`/a//b`, `//`, `/a/{x}/`) is still a `DeploymentException`.
  For precedence, the trailing segment counts as a literal.
- Validation: `PathTemplateTest` (accept and match `/a/b/`, `/a/b` and `/a/b/` do not match each other,
  `/a/{x}/` and `/a//b` refused, precedence) and `EndpointRegistryTest
  .aPathEndingInASlashIsALiteralBesideItsVariableSibling` (`/a/b`, `/a/b/` and `/a/b/{x}` registered
  together, each request resolves to its own template). Before the fix, three of them failed on the
  `DeploymentException`.

## BUG-20261114-01 — Dynamic filter mappings ignore `isMatchAfter`

- Date: 2026-11-14 (found while designing the WebSocket filter, which registers itself with
  `addMappingForUrlPatterns(…, true, "/*")` and must run after the declared filters).
- Symptom: `FilterRegistration.addMappingForUrlPatterns` and `addMappingForServletNames` ignore
  `isMatchAfter`: every dynamic mapping comes after the declared ones, whatever the flag.
- Repro: a descriptor filter `M`, a dynamic filter `A` (`isMatchAfter=true`) then `B` (`false`), all on
  `/*`: a request runs `M,A,B`; the API says `B,M,A`. Same by servlet name.
- Cause: `WebAppDeployer.buildFilterMappings` appended all dynamic mappings after the model's ones;
  `DynamicFilterRegistration.Mapping.isMatchAfter` was recorded but never read.
- Status: FIXED on `feat/websocket`. The order is now the dynamic mappings with `isMatchAfter=false` (call
  order), the model mappings, then the dynamic mappings with `isMatchAfter=true` (call order).
- Validation: `DynamicFilterOrderTest` (by URL pattern and by servlet name) failed with `M,A,B` before the
  fix and passes after it.

## BUG-20261111-01 — In a jlink image, no static resource of a module is served

- Date: 2026-11-11 (reported by Vaadin in mstahv/vaadin-jpms-examples, finding 7: in the jlink image of
  `03-vidocq`, the theme stylesheet `aura/aura.css` answers 404, with the released Vaadin too).
- Symptom: `ServletContext.getResource`, `getResourceAsStream` and `getResourcePaths`, and so the default
  servlet, find nothing under the `META-INF/resources/` of a module linked into the run-time image. The
  same application served from jars (`vidocq:package`) serves them.
- Repro: a module `m` holding `META-INF/resources/a/b.css`, linked with `jlink --add-modules m`. In the
  image, `getResources("META-INF/resources")` and `getResources("META-INF/resources/a")` return nothing,
  `getResources("META-INF/resources/a/b.css")` returns `jrt:/m/META-INF/resources/a/b.css` (checked on
  Temurin 25.0.3).
- Cause: `ClassPathResourceProvider` reads only `jar:` and `file:` locations. In an image, every module's
  code source is `jrt:/<module>` and its resources have `jrt:` URLs: `Loc.of` returns nothing for them, and
  `pathOf` drops a `jrt:` application root or fragment jar. The class loader of an image finds no
  directory, so the `META-INF/resources` lookup that finds the roots of the other tier finds none either.
- Status: FIXED on `fix/jrt-static-resources`. A `jrt:/<module>` application root or fragment jar is read from
  the image's `jrt` file system, like a directory. The roots of the other tier now also include the
  `META-INF/resources/` of the image's modules, found once in the image itself, after the roots the class
  loader names: a module is kept when the class loader returns the first file of its `META-INF/resources/`
  under that module's own `jrt:` URL, so a module the application's loader cannot see is not served, and an
  ordered or excluded module is not added twice. Finding them costs one listing of the image's modules
  (0.7 ms for the 69 modules of a JDK, measured on Temurin 25.0.3), on the first lookup only.
- Validation: `ClassPathResourceProviderImageTest` links a real image with `jlink` (in a process of its own:
  a JDK without `jmods` links from its run-time image, which `jlink` refuses in a JVM patched with
  `--patch-module`) and reads it through its own `jrt` file system: 5 of its 8 tests failed before the fix
  (files, listing, application root, ordered root, exclusion), all pass after it, and so does the whole
  Foy reactor.

## BUG-20261024-01 — The multipart end-to-end test bounded each request to 5 s of disk work

- Date: 2026-10-24 (seen in the downstream rebuild of Vidocq/vauban run 46487, `pr-validate`, `foy-core`;
  CI study of Vidocq/vidocq#285).
- Symptom: `ServletMultipartEndToEndTest.uploadsFileAndFormField`,
  `partsSpillToTheContextTempDirAndAreDeletedAfterTheRequest` and
  `aRelativeWriteLandsInTheLocationAndOutlivesTheRequest` failed with
  `java.net.http.HttpTimeoutException: request timed out` (5.0 s, 5.0 s and 7.6 s). The other 12 tests of
  the class passed in the same run.
- Frequency: 1 failing run out of the 23 CI logs of the study that ran the class (15 Vauban, 8 Chappe
  downstream rebuilds).
- Cause (confirmed): the runner's temporary file system was slow, and the test treated the request's
  5-second bound as a hang guard. In run 46487, the five test classes that create multipart temporary
  files were 5 to 29 times slower than their slowest time in the 22 other runs
  (`MultipartLifecycleTest` 1.683 s against at most 0.061 s, `PartStorageTest` 0.768 s against 0.093 s,
  `MultipartParserTest` 1.555 s against 0.314 s), while the rest of the suite ran at its usual speed.
  The three failing tests are the ones that do the most file operations per request (two spilled parts,
  or one part plus `Part.write`): `fileSizeThreshold` 0 sends every part to disk, so each request
  creates, writes, reads and deletes files under `@TempDir`. The server is slow, not stuck: injecting a
  delay in the file operations makes each request longer by that delay times the number of operations,
  no more.
- Repro: a test-only default file system provider (`-Djava.nio.file.spi.DefaultFileSystemProvider`)
  that adds 300 ms to every file operation under JUnit's `@TempDir` makes the class fail 5 runs out of 5,
  with the CI's exception on `uploadsFileAndFormField` and
  `partsSpillToTheContextTempDirAndAreDeletedAfterTheRequest` (`aRelativeWrite…` still passed at 400 ms;
  the harness adds a flat delay, while a real disk's cost varies with the operation). CPU pressure alone (54 busy loops on 18 cores) did not reproduce it: 0 failures out of 20.
- Status: FIXED on `fix/flaky-multipart-e2e`: the client timeout and the socket read timeout of the
  class become one `EXCHANGE_TIMEOUT` of 60 s. It still fails a hung request; it no longer fails a
  request that is only slow because the disk is. Foy's multipart code is unchanged.
- Validation: with the same 300 ms per file operation, 0 failures out of 50 runs (three parallel loops, one of them with 18 busy loops; 5 out of 5 before); the whole `foy-core` suite and
  the Foy `clean install` pass.

## BUG-20261022-06 — A request runs with the server thread's context class loader, not the application's

- Date: 2026-10-22. Found by Bodoni (JSTL 3.0) while testing `fmt:message` on its Ibarra IT host
  (Vidocq/bodoni BOD-002).
- Symptom: while a filter, a servlet or a JSP handles a request, `Thread.currentThread().getContextClassLoader()`
  is whatever the server thread inherited (the system `AppClassLoader` in a launcher that never set it),
  not the application's loader. Libraries that look things up by name through the context loader
  (`ResourceBundle.getBundle(name, locale, tccl)` in JSTL `fmt:message`, `ServiceLoader.load(...)`, JAXB)
  cannot see the application module's layer: the page renders `???key???`. The Vidocq runtime hid the
  bug because it sets the context loader process-wide; a plain Foy deployment did not.
- Minimal repro: `DeployOptions.defaults(appLoader)` with a loader distinct from the server threads',
  then a servlet that reads its context loader (`RequestContextClassLoaderTest`).
- Cause: Foy knew the application loader only through `DeployOptions.defaults(loader)`, which handed it to
  the component factory and the `@HandlesTypes` resolver and kept it nowhere else.
  `VidocqServletContext.getClassLoader()` answered the caller's context loader, and
  `ChappeServletBridge.handle` started the pipeline thread `foy-request-<n>` with the loader it inherited
  from Chappe's thread. The upgrade handler, the non-blocking I/O callbacks and the session reaper did
  install a loader, but it was that same inherited one. `AsyncContext.start` runnables inherited the
  loader of whichever thread called `start`.
- Status: FIXED on `fix/request-context-class-loader`. `DeployOptions` carries the application loader
  (`applicationLoader`, set by every `defaults(loader, ...)`, `withApplicationLoader`), the servlet
  context keeps it and answers it from `getClassLoader()`. One helper, `ContextLoaderScope`, installs it
  and gives the thread its previous loader back on the way out (exceptions included), and leaves the
  context loader untouched when no loader is known. It covers the request pipeline (request listeners,
  filters, servlet, `RequestDispatcher` forward and include, error pages, async dispatches and
  `AsyncListener` events, which all run on the pipeline thread), the `AsyncContext.start` runnables,
  and the existing uses: upgrade handler `init`/`destroy`, read and write listener callbacks, session
  reaper. It also wraps the whole of `WebAppDeployer.deploy` (initializers, context listeners, component
  instantiation, `JspEngine.deploy`, servlet and filter `init`, the tear-down of a failed deployment) and
  of `Deployment.undeploy` (upgrade handlers, `destroy`, session invalidation, `contextDestroyed`), and
  the bridge's dispatch entry: a cross-context forward, include or async dispatch runs with the target
  context's loader, and the caller's loader comes back when it returns. The request records the context
  of the dispatch running now, so the async cycle (`AsyncContext.start` runnables, `AsyncListener` events,
  fired from any thread) and the upgrade handler a cross-context target opens keep the target's loader
  after the dispatch returned (found by review). Each read or write listener keeps the loader of the
  context that registered it (the dispatch running at `setReadListener`/`setWriteListener`, else the open
  async cycle's), even when the request later moves to another context's async cycle. The captured
  loaders are the deployment's (`ContextLoaderScope.applicationLoaderOf`), never a capturing thread's
  context loader: without an application loader, the context loader is left untouched.
  Tests: `RequestContextClassLoaderTest` (`theRequestRunsWithTheApplicationLoaderAndTheThreadGetsItsOwnBack`,
  `theErrorPageRunsWithTheApplicationLoader`, `asyncStartListenersAndDispatchRunWithTheApplicationLoader`
  failed before the fix; `withoutAnApplicationLoaderTheContextLoaderIsLeftUntouched` pins the null case) and
  `DeploymentContextClassLoaderTest` (`deploymentAndUndeploymentRunTheApplicationWithItsLoader`,
  `aCrossContextDispatchRunsTheTargetWithItsLoaderAndGivesTheCallerItsOwnBack`, both failed before the fix;
  `theAsyncWorkOfAForwardedTargetRunsWithTheTargetLoader` and
  `theAsyncWorkOfACrossContextAsyncDispatchTargetRunsWithTheTargetLoader` failed before the review fix;
  `aReadListenerKeepsTheLoaderOfItsContextAfterACrossContextAsyncDispatch` and
  `aReadListenerOfAForwardedTargetRunsWithTheTargetLoader` failed before the per-listener loader;
  `anUpgradeHandlerOfAForwardedTargetRunsWithTheTargetLoader` pins the upgrade), `ContextLoaderScopeTest`.

## BUG-20261022-05 — A Content-Type set as a header loses its media type

- Date: 2026-10-22. Found while pinning `interceptSpecialHeader` before clearing its SonarJava
  `java:S2259` finding (Vidocq/vidocq#285).
- Symptom: after `setCharacterEncoding("UTF-8")` then `setHeader("Content-Type", "text/html")`,
  `getContentType()` answers `null;charset=UTF-8`. After `setContentType("text/plain")` then
  `setHeader("Content-Type", "text/html")`, `getWriter()` rewrites the header to
  `text/plain;charset=ISO-8859-1`: the header's type is lost on the wire.
- Minimal repro: the two sequences above on an `HttpServletResponseImpl`.
- Cause: `setHeader`/`addHeader("Content-Type", ...)` (through `interceptSpecialHeader`) recorded the
  content type and its charset, but not the media type that `getContentType()` and
  `refreshContentTypeHeader()` compose with the charset: it stayed `null`, or kept the value of an
  earlier `setContentType`.
- Status: FIXED on `fix/infer-races`: a `Content-Type` header records its media type as
  `setContentType` does. Tests: `HttpServletResponseImplTest.aContentTypeHeaderWithoutCharsetKeepsItsMediaType`
  and `theWriterKeepsTheTypeOfTheLastContentTypeHeader` (both failed before the fix);
  `aContentTypeHeaderSetsTheCharsetAndANullOneClearsTheType` pins the unchanged behaviour.

## BUG-20261022-04 — A @WebListener that is also an initializer receives a null @HandlesTypes set

- Date: 2026-10-22. Reported through Vaadin's development mode in a user project
  (threadlocalrandom/VaadinCreate2026) on `vidocq:run`.
- Symptom: with `com.vaadin:vaadin-dev-server`, deployment fails with
  `Foy deployment failed: Cannot invoke "java.util.Collection.toArray()" because "c" is null`, thrown
  from `DevModeInitializer$DevModeClassFinder`. The application's `@Route` and `AppShellConfigurator`
  classes were in its class index.
- Minimal repro: a jar whose `META-INF/services/jakarta.servlet.ServletContainerInitializer` names a
  class that is `@WebListener`, implements `ServletContextListener` and `ServletContainerInitializer`,
  and declares `@HandlesTypes(Marker.class)`, next to a class implementing `Marker`. Its `onStartup`
  receives `null`.
- Cause: a descriptor has a single kind, and `@WebListener` makes it LISTENER. `foy-processor`
  (`ComponentModel`) and the runtime `ClassFileDescriptorReader` kept `handlesTypes` only for the
  INITIALIZER kind. `IndexedHandlesTypesResolver` then saw no handled type and answered `null`.
  Vaadin's `DevModeStartupListener` is such a class.
- Status: FIXED (b7f2870). Both keep `handlesTypes` for any class that implements
  `ServletContainerInitializer`, whatever its kind. A `$$FoyComponent` generated before the fix takes
  precedence over the class-file tier and keeps the empty list: rebuild the jar, or rerun
  `vidocq:generate` without its cache for a dependency jar.
- Validation:
  - `ComponentKindsGenerationTest.webListenerThatIsAlsoAnInitializerKeepsItsHandledTypes`,
    `ClassFileDescriptorReaderTest.webListenerThatIsAlsoAnInitializerKeepsItsHandledTypes` and the
    boot-level `FoyChappeBootListenerInitializerTest` failed before the fix (`[]`, `[]`, `null`).
  - On the user project with `vaadin-dev-server`, the regenerated companion of `DevModeStartupListener`
    lists its 26 handled types. Deployment succeeds, and Vaadin starts its development bundle build.
- Not Foy: the bundle build then fails in Vite, because `vaadin-dev-tools.js` is not copied from the
  jars. Vaadin's `ResourceFolderUtil` cannot list the application layer's `vauban:file:...!/` resource
  URLs, as its `PinnedNpmVersions` warning also shows.

## BUG-20261022-03 — Static text files are served with charset=ISO-8859-1

- Date: 2026-10-22 (seen in the first local run of the nightly OWASP ZAP scan, Vidocq/vidocq#273).
- Symptom: ZAP raises *Charset Mismatch (Header Versus Meta Charset)* (rule 90011, informational) on
  `/` and `/index.html` of `foy-zap-target`: the default servlet answers
  `Content-Type: text/html;charset=ISO-8859-1` for a file whose `<meta charset="UTF-8">` says otherwise.
  The header wins over the meta element, so a UTF-8 page with non-ASCII characters is shown garbled.
- Minimal repro: `curl -sI http://127.0.0.1:18081/index.html` on the running target
  (`zap-foy-local.sh <worktree> probe`).
- Cause hypothesis: `HttpServletResponseImpl.refreshContentTypeHeader` adds `ISO-8859-1` to every
  `text/*` type when no charset was set, also when the body is written through `getOutputStream`, which
  the default servlet uses. Tomcat names a charset only when one was set or `getWriter` was called.
- Status: FIXED on `fix/static-charset`: `refreshContentTypeHeader` names a charset only when one was
  set, configured for the context, or fixed by `getWriter()` (which still resolves `ISO-8859-1` by
  default); `getCharacterEncoding()` keeps answering `ISO-8859-1`. Tests:
  `HttpServletResponseImplTest.aTextTypeWrittenAsBytesNamesNoCharsetThatWasNeverSet` (failed before the
  fix) and `theWriterStillNamesTheCharsetItWrites`. Official Servlet TCK, full suite, run with the fix.

## BUG-20261022-02 — The session cookie has no SameSite attribute

- Date: 2026-10-22 (found by the first local run of the nightly OWASP ZAP scan, Vidocq/vidocq#273).
- Symptom: ZAP raises *Cookie without SameSite Attribute* (rule 10054, risk Low) on every response of
  `foy-zap-target` that creates a session: `Set-Cookie: JSESSIONID=...; Path=/; HttpOnly`. A browser
  that does not default to `Lax` sends the session cookie on cross-site requests, which helps
  cross-site request forgery.
- Minimal repro: `ServletSessionEndToEndTest.theSessionCookieIsSameSiteLaxByDefault`.
- Cause: `ChappeServletBridge.sessionCookieHeader` emitted the attributes of `SessionCookieConfig`
  only, and the configuration has none by default.
- Status: FIXED on `ci/zap-nightly`: the session cookie is `SameSite=Lax` unless the application sets a
  `SameSite` attribute (`theSameSiteAttributeOfTheApplicationWins`). The default is the container's:
  `SessionCookieConfig.getAttribute("SameSite")` stays `null`.

## BUG-20261022-01 — The container's error page does not escape the sendError message

- Date: 2026-10-22 (found by the first local run of the nightly OWASP ZAP scan, Vidocq/vidocq#273).
- Symptom: ZAP raises *Cross Site Scripting (Reflected)* (rule 40012, risk High) on
  `/missing?item=</h1><scrIpt>alert(1);</scRipt><h1>` of `foy-zap-target`, whose servlet calls
  `sendError(404, "No such item: " + item)`: the script comes back as markup in the 404 page.
- Minimal repro: `HttpServletResponseImplTest.sendErrorEscapesTheMessageInTheDefaultErrorPage`.
- Cause: `HttpServletResponseImpl.sendError(int, String)` wrote the message into its HTML page as is. An
  application often puts a request value in that message, and Tomcat and Jetty escape it.
- Status: FIXED on `ci/zap-nightly`: the message is HTML-escaped in the page (`&`, `<`, `>`, `"`, `'`);
  `errorMessage()`, behind the `jakarta.servlet.error.message` attribute, stays raw.

## BUG-20261021-02 — The endless-chunked test bounded the upload below the kernel's socket buffers

- Date: 2026-10-21 (seen in the downstream rebuild of chappe#39's validation, Chappe run 199).
- Symptom: `ChunkedBodyLimitEndToEndTest.anEndlessChunkedBodyIsCutOffAfterTheAnswer` failed with
  `wrote 10690920 bytes`: the writer had stopped (the server did cut the upload off), but past the
  test's bound of 10 MiB.
- Cause: the bound assumed the client could write little more than chappe's drain (`maxDrainSize`,
  1 MiB). It also fills the kernel's socket buffers before its writes fail: on Linux, autotuning grows
  them up to 6 MiB on the receiving side and 4 MiB on the sending side by default (`tcp_rmem`,
  `tcp_wmem`), so about 11 MiB can be written against a correct server. The test is right in intent,
  its bound was too tight; nothing in the server is wrong.
- Status: FIXED on `test/chunked-cutoff-bound`: the bound becomes 64 MiB. The writer stopping within
  15 s (asserted just before) is what rules out an unbounded drain; the byte bound only catches a
  drain far beyond the limit.

## BUG-20261021-01 — An exception after flushBuffer() can lose the flushed bytes

- Date: 2026-10-21 (seen in the downstream rebuild of chappe#38's validation, which changes nothing on
  this path).
- Symptom: `ServletStreamingEndToEndTest.exceptionAfterCommitAbortsTheConnection` failed once
  (`connection closed before the status line`), then passed on the next run with the same Foy and the
  same Chappe code: the client saw the connection close before any byte of the response, although the
  servlet had written `partial` and called `flushBuffer()` before throwing.
- Minimal repro: the test itself. On Linux CI it failed in 2 of 4 runs (Vidocq/chappe runs 181 and 199,
  job `pr-validate`, `foy-core`); on macOS (Apple M5 Max) it failed 20 times out of 20.
  `ResponsePipeTest.abortDeliversTheBufferedBytesThenMakesTheReaderThrow` is the deterministic form:
  write `partial`, abort, then read.
- Cause (confirmed): after the commit, an exception makes `ChappeServletBridge` call `res.abortBody(...)`.
  The head and the first chunk travel through `ResponsePipe`, which Chappe drains; `ResponsePipe`'s reader
  checked the abort before the buffered bytes, and `available()` reported 0 once aborted. When the abort
  came before Chappe's first read, the flushed bytes were dropped, and Chappe, which writes the head
  together with the first body bytes, never wrote the head. `flushBuffer()` means the bytes were written
  to the client (Servlet 6.1, `ServletResponse.flushBuffer`).
- Status: FIXED on `fix/abort-delivers-flushed-bytes`: the reader hands out the bytes already in the
  pipe, then fails; `available()` reports them. The client receives the head and `partial`, then the
  connection ends without the last chunk, as the test expects.
- Validation: the unit test failed before the fix; the end-to-end test went from 20 failures out of 20
  runs to 0 out of 20 (macOS); the whole Foy build passes.

## BUG-20261015-01 — @HandlesTypes gets null in a jlink image

- Date: 2026-10-15 (reported by the Vidocq session, PRs Vidocq/vidocq#257 and Vidocq/vauban#165).
- Symptom: a Vaadin 25 application linked with `vidocq:jlink` fails at boot. The log shows
  "ServletContainerInitializer is called but the provided set of classes is 'null'. class
  com.vaadin.flow.di.LookupInitializer should always be present", then "Foy deployment failed:
  The application Lookup instance is not found in VaadinContext". The same application boots
  under run, dev and package.
- Minimal repro: on any JDK (the JDK is itself an image), call `ApplicationSources.scanRoots`
  with `jrt:/java.logging`, the form of a linked module's code source. It returns an empty list,
  so `ClassFileHandlesTypesScanner` never scans that module. At boot, an initializer whose
  component source is `jrt:/java.logging` and that handles `java.util.logging.Formatter`
  receives `null`.
- Cause: `scanRoots` kept only `file:` roots. In a jlink image every module's code source is
  `jrt:/<module>`. Since vidocq#246, jars copied with brick enrichment carry no
  `META-INF/foy/class-index.list`: the processors see only the hinted classes, so the index
  cannot cover the whole jar. For such jars Foy relies on the class-bytes scan, which skipped
  every module of the image. A module that does carry an index is still answered from it.
- Status: FIXED (28318c9). `scanRoots` maps a `jrt:/<module>` root to that module's directory in the
  `jrt` file system, `/modules/<module>`. It leaves the root out when the image has no such
  module, or when the root is below a module. The scanner walks that directory like any other.
- Validation:
  - `ApplicationSourcesTest.scanRootsKeepsJrtModuleRootsOfALinkedImage` and
    `ClassFileHandlesTypesScannerTest.jrtModuleRootIsScanned` both failed before the fix. The
    second one finds `java.util.logging.SimpleFormatter` as a `Formatter` subtype in
    `jrt:/java.logging`.
  - The boot-level `FoyChappeBootJrtRootsTest` maps an initializer to `jrt:/java.logging` through
    `componentSource`. Its set was `null` before the fix; it now holds the module's formatters.
  - `scanRootsLeavesOutAJrtRootOfAnUnknownModule` and
    `scanRootsDeduplicatesJrtRootsAndLeavesOutRootsBelowAModule` cover the edge cases.
  - On 2026-10-15 the Vidocq session rebuilt its Vaadin 25 jlink image from e7c6f65.
    `LookupServletContainerInitializer` now receives its classes, and the "LookupInitializer
    should always be present" failure is gone. The boot then stops on a Vauban `uses` issue
    (`InstantiatorFactory`), which is unrelated to Foy.
- Static resources under `jrt:` roots work. With Vidocq/vauban#168 also applied, the same image
  served `GET /` with status 200 and served the main bundle `VAADIN/build/generated-*.js` from a
  `jrt:` module (Vidocq session report).
- Not covered: `web-fragment.xml` discovery under `jrt:` roots. Neither the report nor the tests
  exercise it.

## BUG-20261015-02 — JSP property-group patterns do not dispatch to the JSP engine

- Date: 2026-10-15.
- Module: `foy-core` (`WebAppDeployer`).
- Symptom: when a request matches a servlet mapping and a JSP property-group pattern,
  Foy dispatches to the application servlet even when the JSP pattern is more specific
  or identical.
- Minimal repro: `WebAppDeployerEndToEndTest.jspPropertyGroupMappingsTakePrecedenceOverServletMappings`;
  the official Pages TCK reproduces it in `URLClientIT`.
- Cause: the live dispatcher only contained servlet registration mappings, so it never
  considered JSP property-group patterns when selecting a target.
- Status: FIXED on branch `fix-jsp-property-group-precedence`. The deployed JSP servlet
  now receives the group routes before servlet mappings, preserving the dispatcher's
  normal specificity ordering and the JSP servlet's initialization-failure response.
- Validation: the regression failed before the change and passes after it (both the
  more-specific and identical-pattern cases). In the official Pages TCK, two of the
  three `URLClientIT` methods now pass; the remaining prefix-pattern case reaches Ibarra
  but returns 404 because its router reads `getServletPath()` without `getPathInfo()`.
  That follow-up belongs to the Ibarra adapter.

## BUG-20261013-05 — JSP forwards cannot preserve application wrappers inside an include

- Date: 2026-10-13.
- Symptom: a page engine forwarding its current application response chain during an
  INCLUDE gets ignored status/header/reset operations and no forward completion;
  peeling response wrappers instead loses application transformations and cached writers.
- Minimal repro: include twice, add application response wrappers with writers cached
  before forwarding, write pending caller content, and forward to a target setting
  status 207 and writing `target`. Ordinary dispatch retains `discardTARGET`, status
  200 and no target headers. Retained asynchronous responses also lose target policy.
- Cause: the normal Servlet forward intentionally preserves the enclosing INCLUDE
  response policy. JSP forwarding needs an explicit container operation ending the
  page inclusion chain, without changing opaque application wrapper delegates.
- Status: FIXED. Additive `JspEngine.ForwardDispatcher.forwardFromJsp` retains the
  current wrapper chain and applies forward policy per operation only to Foy-owned
  INCLUDE scopes. Servlet reset and completion remain container-owned. Async dispatch
  retains the response captured by `startAsync(request, response)`. Ownership is
  confined to the operating thread, and partial scope acquisition is rolled back.
- Validation: ten HTTP regressions in `JspForwardDispatcherTest` cover nested
  wrappers, cached writers/streams, asynchronous completion/dispatch, exceptions,
  missing targets through HTTP and generic wrappers, concurrent original references
  and partial acquisition cleanup. Four original behavior failures, the thread-policy
  leak and generic-wrapper silent 200 were reproduced before their fixes. On 2026-10-14,
  a generic wrapper forwarding to an existing target reproduced `discardTARGET`
  instead of `TARGET` and zero application resets instead of one. Reset now uses
  the current forwarding response view, so INCLUDE scope policy and application
  overrides both apply. The initial focused dispatch/async/error suite passed
  101 tests with zero failures, errors or skips:
  `./mvnw -o -ntp -pl foy-core -am '-Dtest=JspForwardDispatcherTest,DispatcherSemanticsTest,ServletDispatcherTest,AsyncSupportedDispatchTest,*Async*Test,ErrorPageDispatchTest' -Dsurefire.failIfNoSpecifiedTests=false test`.
  Final rebased normal reactor: `./mvnw -o -ntp -Dmaven.repo.local=/private/tmp/ibarra-forward-m2 test`
  passes 1307 tests with zero failures, errors or skips, including all ten HTTP regressions.
  Related Ibarra tracking: IBARRA-119 and IBARRA-130.

## BUG-20261013-04 — an async cycle started in an error page never runs

- Date: 2026-10-13 (final fix wave of the dispatch batch).
- Symptom: an error page that calls `startAsync()` (or `startAsync(req, res)`) and then
  `AsyncContext.dispatch()` gets an empty response. The dispatch never runs, and no exception tells the
  application.
- Minimal repro: a servlet calls `sendError(500)`. The `<error-page>` location is async-supported; it calls
  `startAsync(req, res)` then `dispatch()`. The client receives an empty body.
- Cause: `ChappeServletBridge` runs the async cycles (`runAsyncCycles`) before the error handling
  (`maybeHandleError`), so a cycle opened by the ERROR dispatch is never driven. A zero-argument
  `startAsync()` also binds the container request, not the `ErrorDispatchRequest`.
- Investigation: pinned by `ErrorPageDispatchTest.startAsyncInAnErrorPageThrowsIse` and
  `startAsyncWithRequestAndResponseInAnErrorPageThrowsIse`.
- Status: FIXED (d32ec2d). `startAsync()` and `startAsync(req, res)` throw `IllegalStateException` during an ERROR
  dispatch, so the gap is no longer silent. Driving the cycle after an ERROR dispatch stays out of scope.

## BUG-20261013-03 — forward and include put the container wrapper above an HTTP application wrapper instead of under it

- Date: 2026-10-13 (review of the BUG-20261009-01 fix).
- Symptom: when an application passes an `HttpServletRequestWrapper` (or `HttpServletResponseWrapper`)
  to `forward`/`include`, the target does not receive the object the application passed (section
  6.2.2): it receives the container's `ForwardedRequest`/`IncludedRequest` wrapping it. The application
  wrapper's overrides of `getParameter*`, the path methods and `getAttribute` are hidden, because the
  dispatch wrapper answers them itself. Tomcat puts its dispatch wrapper under the application's chain
  for HTTP wrappers too (`ApplicationDispatcher.wrapRequest`).
- Minimal repro: servlet `C` calls `getRequestDispatcher("/T").forward(new HttpServletRequestWrapper(req) {
  getParameter -> "h" }, resp)`; `T` reads `getParameter("p")` → `null` instead of `h`.
  `DispatcherSemanticsTest.anHttpWrapperIsStillPassedAsBefore` pinned the old behaviour through a
  delegated method (`getHeader`).
- Cause: `RequestDispatcherImpl` only hooks the lowest *non-HTTP* wrapper (BUG-20261009-01). When the
  outer object is HTTP, it still wraps the outer object in the dispatch wrapper.
- Status: FIXED by 99d40d1. `RequestDispatcherImpl` now finds the first *container* request/response
  of the chain (`HttpServletRequestImpl`, `ForwardedRequest`, `IncludedRequest`, `AsyncDispatchRequest`,
  `ErrorDispatchRequest`; `HttpServletResponseImpl`, `IncludedResponse`) and hooks the dispatch wrapper
  under the application wrapper right above it (`hookAbove`), HTTP or not, restoring the chain in
  `finally`. `ErrorDispatchRequest` became public for the check. Pinned by
  `DispatcherSemanticsTest.anHttpWrapperPassedTo{Forward,Include}IsTheObjectTheTargetReceives`,
  `anHttpResponseWrapperPassedToIncludeIsTheObjectTheTargetReceives`,
  `theHttpWrapperChainIsRestoredAfterForwardAndInclude`,
  `aFilterWrappingOnForwardComposesWithASecondDispatch`,
  `anHttpWrapperDelegatesTheDispatchPathsToTheDispatchWrapper` and
  `aFilterWrapperOverAnApplicationWrapperComposesWithASecondDispatchAndBothChainsAreRestored`.
  Full official TCK (`run-official-tck-servlet6.1.sh --all`, branch build): 1714 tests, 5 known JSP
  errors, identical per class to the run before the change. Official TCK subset (dispatch, wrapper,
  filter-dispatcher, dispatcher-type, async and error-page classes): 309 tests, 0 failures, 0 errors.
- Stricter behaviour (48d534f): the request (and, for include, the response) must be, or wrap, the
  container's objects. A request that is neither a container object nor wraps one (for example an application-implemented `HttpServletRequest` that only delegates) is now
  rejected with `ServletException("the request and response must be, or wrap,
  the objects the container passed (RequestDispatcher)")`, as the `RequestDispatcher` Javadoc requires.
  Pinned by `DispatcherSemanticsTest.aRequestThatDoesNotWrapTheContainersIsRejected`.

## BUG-20261013-02 — FoyChappeBoot fails on the module path: foy-core does not declare `uses CdiContextListeners`

- Date: 2026-10-13 (vidocq PR 245, `vidocq-runtime-it-foy-servlet` red in CI).
- Symptom: booting through `FoyChappeBoot` with Foy on the module path fails with
  `ServiceConfigurationError: io.vidocq.foy.spi.cdi.CdiContextListeners: module io.vidocq.foy.core does
  not declare 'uses'` (`FoyServletModulePathTest`, `FoyServletContextPathTest` in vidocq).
- Minimal repro: `LayeredProvidersTest.theModuleMayLoadTheCdiContextListenersService`.
- Cause: the BUG-20261012-02 fix (foy#38) moved the `ServiceLoader.load` call for the CDI context
  listeners from `foy-chappe` (which declares `uses`) to `ApplicationSources.providers` in `foy-core`,
  whose `module-info.java` did not declare the service. The foy unit tests that ran it did so on a
  class path or with a service already declared, so only the runtime's module-path IT saw it.
- Status: FIXED by `uses io.vidocq.foy.spi.cdi.CdiContextListeners;` in `foy-core`'s `module-info.java`.

## BUG-20261013-01 — the case check does not detect case folding on Linux case-insensitive mounts

- Date: 2026-10-13 (final review of the security batch).
- Symptom: on a Linux case-insensitive mount (ext4 casefold, vfat/exFAT, CIFS, some container bind
  mounts), a directory resource root still serves `/STATIC/x.txt` from `static/x.txt`, around a
  `/static/*` constraint: the BUG-20261011-05 bypass remains there.
- Minimal repro: by code reading; deploy a directory resource root on a casefold or vfat mount with a
  constraint on `/static/*` and request `/STATIC/x.txt`. Not pinned by a test (no such mount on CI).
- Cause: `ResourcePaths.realNameMatches` reads the real name through `toRealPath(NOFOLLOW_LINKS)`, which
  corrects the case only where the JDK's file system reports case-insensitive-and-preserving (macOS,
  and the real path on Windows). On Linux it returns the requested spelling.
- Status: OPEN (documented limit, in the `realNameMatches` Javadoc, `usage.adoc` and `internals.adoc`:
  serve static resources from jars or from a case-sensitive file system on such hosts). Fix direction:
  a per-segment exact-name check against the directory listing, at a cost per request.

## BUG-20261012-02 — a provider module in two layers registers its CDI context listeners twice

- Date: 2026-10-12 (foy#38).
- Symptom: under Vidocq, the startup report lists `VaubanWebContextsListener` twice, and each
  request and session event activates and deactivates the CDI contexts twice.
- Minimal repro: `LayeredProvidersTest`, where the same provider module sits in a parent layer and in a
  child layer whose loader delegates to the parent one.
- Cause: Vidocq re-layers the application over the boot layer, so `io.vidocq.foy.cdi.vauban` is in
  both layers. `ServiceLoader.load(service, loader)` with the application layer's loader returns its
  provider once per layer. `ServletContainerInitializer` discovery had the same exposure.
- Status: FIXED by `ApplicationSources.providers`, which keeps the first provider of each class
  name (the child layer's), for the CDI context listeners and the initializers.

## BUG-20261012-01 — components of an excluded fragment stay deployed under a shared class loader

- Date: 2026-10-12.
- Symptom: with an absolute ordering that excludes a fragment, its servlets, filters, listeners
  and `ServletContainerInitializer`s are still deployed when the harness loads the classes of
  several jars from one class loader (vidocq#228, `Aordering4Tests.absoluteOrderingTest`).
- Minimal repro: `FoyChappeBootFragmentsTest.aSharedLoaderHarnessExcludesTheFragmentThroughComponentSource`
  (classes load parent-first from `shared.jar`, `META-INF/web-fragment.xml` is found in `ex.jar`).
- Cause: a component was attributed to a jar by the code source of its class only, which names the
  shared jar and not the jar of the fragment.
- Status: FIXED by `FoyChappeBoot.Builder#componentSource`, which attributes each class to its real
  jar for the exclusions, the application roots and the initializers.

## FOY-TLD-001 · 2026-10-11 · A factory can hide its actual listener class

- Symptom: an interface/base descriptor type bypasses deduplication by actual
  listener class when its factory constructs a subtype.
- Minimal repro: `TldListenerLifecycleTest.factoryTypesMustIdentifyTheExactConstructedClassForDeduplication`.
- Cause: `type.isInstance` accepts subtypes while the container deduplicates by
  the declared type before constructing listeners.
- Status: FIXED; factories must return the exact declared class.

## BUG-20261011-01 — duplicate JSP taglib fields overwrite earlier values

- Date: 2026-10-11.
- Symptom: repeated `taglib-uri` fields silently select the last URI.
- Minimal repro: `JspConfigurationTest.duplicateTaglibFieldsAreRejectedInsteadOfSilentlyOverwriting`.
- Cause: collecting fields with `Map.put` loses duplicates.
- Status: FIXED in the JSP-engine SPI branch; reject duplicates and unknown fields.

## BUG-20261011-02 — existing Vauban request-scope test prevents a full local install

- Date: 2026-10-11.
- Symptom: `FoyWebExtensionTest.requestScopedThroughFoyChappeBoot` gets HTTP 500
  with `ContextNotActiveException: RequestScope is not active`.
- Minimal repro: Java 25, local Vauban 0.4.0-SNAPSHOT, `./mvnw -o -ntp -pl foy-cdi-vauban -am test -Dtest=FoyWebExtensionTest#requestScopedThroughFoyChappeBoot -Dsurefire.failIfNoSpecifiedTests=false`.
- Cause hypothesis: existing Vauban request activation gap, also referenced as
  vauban#147 in BUG-20261010-07; unrelated to JSP service discovery.
- Status: FIXED upstream by Vauban `f420ea84` (`RequestContextController` and
  `@ActivateRequestContext`, vauban#147). Verified 2026-10-13: `FoyWebExtensionTest` passes in full
  (11/11, `requestScopedThroughFoyChappeBoot` included) against the current Vauban 0.4.0-SNAPSHOT,
  with no Foy change.

Tracking of reproducible bugs. Convention: see `../CLAUDE.md` (workspace root).

Statuses: `OPEN` → `INVESTIGATING` → `FIXED` (commit hash) → `CLOSED`.

---

## BUG-20260611-01 — chunked request with HTTP trailers never gets a response (connection hangs)

- **Date**: 2026-06-11
- **Status**: FIXED (foy PR #2 + chappe PR #2/#3 — see investigations)
- **Module**: `foy-chappe` / chappe transport (trailer parsing after the final chunk)
- **Symptom**: a `Transfer-Encoding: chunked` request carrying trailer fields
  gets **no response at all** — the connection stays open and silent. A client
  reading the socket without `SO_TIMEOUT` blocks forever (this froze the first
  full Servlet TCK run: `HttpServletRequest40Tests.TrailerTest` stuck in
  `Socket.read()`, thread dump captured 2026-06-11).
- **Minimal reproduction**:
  ```
  ./run-official-tck-servlet6.1.sh "-Dtest=HttpServletRequest40Tests#TrailerTest"
  # or: send POST with Transfer-Encoding: chunked, a body chunk, then
  # "0\r\nmyTrailer: foo\r\n\r\n" — no bytes ever come back
  ```
- **Suspected cause**: the chunked decoder does not consume/parse trailer
  fields after the terminal `0\r\n` chunk, so the request never completes and
  the dispatch never fires (or blocks reading what it thinks is more body).
  `request.getTrailerFields()` (Servlet 4.0 §) depends on the same parsing.
  Related TCK fallout: the rest of `HttpServletRequest40Tests` (10/11 errors).
- **Investigations**:
  - 2026-06-11 : found during the first full Servlet 6.1 TCK measurement run
    (see `TCK.md` §3.2 and §5). Mitigated harness-side with a JUnit global
    timeout (`junit-platform.properties`) so measurement runs cannot freeze;
    the implementation gap itself remains open. Audit hint: see the workspace
    memory of CHAPPE-004-style single-read bugs — the trailer path may be
    another "assumes everything arrives in one read()" case.
  - 2026-06-12 : full root-cause chain identified and fixed — FOUR stacked
    issues, none of them the initially suspected chunked decoder:
    1. chappe threw the parsed trailer fields away → exposed via
       `Request.trailers()` (chappe PR #2);
    2. chappe's `Router.mount`/`withPathParams` anonymous wrappers fell back
       to the `trailers()`/`onDisconnect()` interface defaults (CASSINI-002
       pattern) → `ForwardingRequest` + reflective parity test (chappe PR #3);
    3. foy inherited the spec-default `getTrailerFields()` (empty map) →
       implemented on `chappe.trailers()` (lowercase keys) +
       `isTrailerFieldsReady()` on body-EOF tracking;
    4. the REAL hang: the TCK 6.1.0 client reads the response to EOF on a
       keep-alive connection and relies on the container's keep-alive
       timeout — chappe's idle timeout was a silent no-op
       (`setSoTimeout` on a `SocketChannel`, CHAPPE-005) → `BoundedReads`
       watchdog (chappe PR #3); upstream later fixed the test itself
       (`Connection: close`, jakartaee/servlet `079ceb29cb`).
    Also fixed here: `foy-tck` froze `foy.version=0.1.0-SNAPSHOT` while the
    reactor is 0.2.0 — the TCK was validating stale M2 jars (same trap as
    cassini-tck); bumped, with a warning comment. `TrailerTest` now PASSES.

## BUG-20261007-01 — form POST parameters ignored

- **Date**: 2026-10-07
- **Status**: FIXED (this commit)
- **Module**: `foy-core` / `HttpServletRequestImpl`
- **Symptom**: `getParameter*` only read the query string; an
  `application/x-www-form-urlencoded` POST body never became parameters (§3.1.1).
- **Minimal reproduction**: `ServletFormParametersEndToEndTest`.
- **Suspected cause**: M1 shortcut ("query-string only for this milestone").

## BUG-20261008-01 — declared filter registrations expose no mappings

- **Date**: 2026-10-08
- **Status**: FIXED (this commit)
- **Module**: `foy-core` (`WebAppDeployer.registerStatic`)
- **Symptom**: for a filter declared in web.xml, a web fragment or by `@WebFilter`,
  `ServletContext.getFilterRegistration(name).getUrlPatternMappings()` and
  `getServletNameMappings()` are empty, although the filter is mapped and invoked.
  TCK: `spec.annotationservlet.webfilter.WebFilterTests.test2` (forward1).
- **Minimal reproduction**: deploy a model with filter `f` mapped to `/x` and to servlet `a`,
  then `ctx.getFilterRegistration("f").getUrlPatternMappings()` → `[]`
  (`WebAppDeployerEndToEndTest.declaredRegistrationsExposeTheirMappings`).
- **Suspected cause**: `registerStatic` called `ctx.registerStaticFilter(name, type, params,
  async)` without the model's filter mappings; routing used the model directly, so only the
  introspection API was wrong. Servlet registrations already received their patterns.
- **Investigations**:
  - 2026-10-08 : found while routing the TCK harness through the product merge (Task 3.10 review).
    Fixed: the model mappings of each declared filter are added to its static registration
    (URL patterns and servlet names, with their dispatcher types); routing unchanged.

## BUG-20261008-02 — a filter mapped by URL pattern and by servlet name runs twice for one request

- **Date**: 2026-10-08
- **Status**: FIXED (4393baf, 2026-10-09, Phase 4 Task 4.4)
- **Module**: `foy-core` (`WebAppDeployer.buildFilterMappings`, `FilterRegistry` chain building)
- **Symptom**: a filter with a `<url-pattern>` mapping and a `<servlet-name>` mapping that both
  match the same request is invoked twice in the chain. Tomcat invokes it once (§6.2.4: the chain
  is built from the matching mappings, a filter appears once).
- **Minimal reproduction**: filter `f` mapped to `/x` and to servlet `a`, servlet `a` mapped to
  `/x`; `GET /x` → `f.doFilter` runs twice.
- **Suspected cause**: servlet-name mappings are expanded into the target servlet's URL
  patterns (one `FilterMapping` per pattern) and the chain is assembled from every matching
  mapping with no deduplication by filter name.
- **Investigations**:
  - 2026-10-08 : noted during the Task 3.10 review; left unfixed (Phase 4 dispatch work).
  - 2026-10-09 : cause confirmed. Expanding servlet-name mappings into URL patterns also broke the
    §6.2.4 order (URL-pattern matches before servlet-name matches), applied a servlet-name filter
    to requests another servlet serves, gave named dispatches the `/*` filters instead of the
    target's servlet-name filters, and ignored `<servlet-name>*</servlet-name>`.
- **Fix**: `FilterMapping` is either a URL-pattern or a servlet-name mapping (never
  expanded); `FilterRegistry.chainFor(path, type, servletName)` returns the URL-pattern matches in
  declaration order, then the servlet-name matches (`*` = every servlet), each filter at most once;
  a named dispatch passes no path, only the target's name. Tests: `FilterRegistryServletNameTest`,
  `WebAppDeployerEndToEndTest.filterMappedByUrlAndServletNameRunsOnce` and siblings.

## BUG-20261009-01 — forward/include drop a non-HTTP application wrapper passed to the dispatcher

- **Date**: 2026-10-09
- **Status**: FIXED (the dispatch wrapper goes under the lowest non-HTTP application wrapper, restored in a finally, 1de5b96; review round 37a7de4)
- **Module**: `foy-core` (`RequestDispatcherImpl.unwrapHttp` / `unwrapHttpResponse`)
- **Symptom**: when a servlet or filter passes a plain `ServletRequestWrapper` (or
  `ServletResponseWrapper`) that is not an `HttpServletRequest` to `forward`/`include`, the target
  receives the inner HTTP request (wrapped by the container's dispatch wrapper), not the
  application's wrapper. Section 9.1/6.2.2: the target must see the objects that were passed in.
  HTTP wrappers (`HttpServletRequestWrapper`) are kept.
- **Minimal reproduction**: servlet `C` calls
  `getRequestDispatcher("/T").include(new ServletRequestWrapper(req) { getParameter -> "w" }, resp)`;
  `T` reads `getParameter(...)` → the wrapper's override is not seen.
- **Suspected cause**: the dispatcher unwraps to the first `HttpServletRequest` to build the
  `ForwardedRequest`/`IncludedRequest`; the dispatch wrapper should instead be inserted under the
  application's wrapper chain (Tomcat `ApplicationDispatcher.wrapRequest`).
- **Investigations**:
  - 2026-10-09 : noted during the Task 4.4 fix round; no failing TCK test identified.
  - 2026-10-13 : fixed in 1de5b96. `RequestDispatcherImpl` sets the `ForwardedRequest` /
    `IncludedRequest` / `IncludedResponse` under the lowest non-HTTP wrapper with
    `setRequest`/`setResponse` and restores it in a `finally`; `Invoker.invoke` takes
    `ServletRequest`/`ServletResponse`. Pinned by `DispatcherSemanticsTest`
    (`aPlainRequestWrapperPassedToIncludeReachesTheTarget`,
    `aPlainRequestWrapperPassedToForwardReachesTheTarget`,
    `aPlainResponseWrapperPassedToIncludeReachesTheTarget`,
    `theApplicationChainIsRestoredAfterTheDispatch`,
    `nestedDispatchesUnwindTheApplicationChainInOrder`, `anHttpWrapperIsStillPassedAsBefore`).
    Review round 37a7de4 added `theApplicationChainIsRestoredAfterAForward` and
    `aPlainResponseWrapperPassedToForwardReachesTheTarget`.
    Out of scope: the async dispatch path (`ChappeServletBridge` async `dispatch`) still wraps the
    container request, not `AsyncContext.getRequest()`.

## BUG-20261009-02 — getServletPath/getPathInfo are not percent-decoded

- **Date**: 2026-10-09
- **Status**: FIXED (1906b44, fix round in the following `fix(core)` commit — Task 4.5b)
- **Module**: `foy-core` (`ChappeServletBridge.handle`, `HttpServletRequestImpl`)
- **Symptom**: the bridge derives the servlet path and path info from the raw chappe
  `request.path()`, which is not percent-decoded. Servlet 6.1 section 3.6 (and the
  `getServletPath`/`getPathInfo` Javadoc) require decoded values. Mapping and static resource
  lookup therefore see the encoded form: `GET /my%20file.txt` answers 404 although the WAR holds
  `/my file.txt`.
- **Minimal reproduction**: deploy a resource `/my file.txt` (container default servlet), then
  `GET /ctx/my%20file.txt` → 404; a servlet mapped `/a b` is not reached by `/a%20b`.
- **Suspected cause**: no decoding step between the chappe request path and the dispatcher;
  `getRequestURI` must stay raw, the servlet path and path info must be decoded (UTF-8), with the
  default servlet's encoded-separator check (`ResourcePaths`) kept against double encoding.
- **Investigations**:
  - 2026-10-09 : found during Task 4.5 (default servlet). The default servlet refuses encoded
    `.`, `/`, `\` and NUL, so the raw path is not a traversal risk today.
  - 2026-10-09 : fixed by `RequestPaths.canonicalize` (section 3.5.2), called once in
    `ChappeServletBridge.handle`: path parameters stripped from every segment, encoded `/`, `\`,
    NUL, raw `\`, control and non-ASCII characters refused with 400 (Tomcat
    `encodedSolidusHandling=reject`), one UTF-8 percent-decoding (malformed → 400), dot segments and
    repeated slashes normalised (`..` above the root → 400). Servlet/filter mapping, the default
    servlet and the security enforcer see the canonical path (kept on the request);
    `getRequestURI`/`getRequestURL` stay raw. A 400 honours a status error page. Dispatch paths
    (`getRequestDispatcher`, `DispatchResolver`) are normalised but not decoded again; one climbing
    above the root gets no dispatcher. Tests: `RequestPathsTest`, `RequestPathCanonicalisationTest`.
  - 2026-10-09 (fix round) : a zero-argument `AsyncContext.dispatch()` on an application-wrapped
    request now uses the canonical path found through the wrapper chain
    (`HttpServletRequestImpl.canonicalDispatchUri`); the context path is removed on a segment
    boundary (`/ctx;x=1/a` → `/a`, `/ctx2/a` → 404); segments made only of dots and spaces
    (`...`, `..%20`) are refused with 400; `OPTIONS *` is dispatched unchanged (superseded by
    BUG-20261209-128: the bridge answers it).

## BUG-20261009-03 — error dispatch shows the error-page location's paths only to the default servlet

- **Date**: 2026-10-09
- **Status**: FIXED (`ErrorDispatchRequest` gives every error-page target the location's paths, URI and mapping, 926deae; relative dispatcher resolved against the location, 3fd3288)
- **Module**: `foy-core` (`ChappeServletBridge.maybeHandleError` / `errorTargetRequest`)
- **Symptom**: on an ERROR dispatch the target receives the original request, whose
  `getServletPath`/`getPathInfo` describe the failing request, not the error-page location
  (section 10.9: the error dispatch behaves like a forward to the location). Only the container
  default servlet gets a wrapper with the location's paths (an `instanceof DefaultServlet` special
  case), so that static error pages are found.
- **Minimal reproduction**: error page `500 → /err` mapped to a servlet printing
  `req.getServletPath()`; a servlet throwing → the error servlet prints the failing servlet's path.
- **Suspected cause**: `maybeHandleError` invokes the target with the container request instead
  of a forward-style wrapper; generalise `errorTargetRequest` to every target once the TCK impact
  is checked.
- **Investigations**:
  - 2026-10-09 : special case introduced by Task 4.5; generalisation deferred.
  - 2026-10-13 : fixed in 926deae. `ErrorDispatchRequest` replaces the `DefaultServlet`-only wrapper
    and overrides `getServletPath`, `getPathInfo`, `getRequestURI`, `getRequestURL` and
    `getHttpServletMapping` from the `DispatchTarget` (Servlet 6.1 section 10.9.1); the query string,
    parameters and `jakarta.servlet.error.*` attributes are unchanged. Static error pages still pass.
    Pinned by `ErrorPageDispatchTest#anErrorPageSeesTheLocationsServletPath`,
    `anErrorPageAfterAnExceptionSeesTheLocationsPaths`, `theHttpServletMappingOfAnErrorPageIsTheLocations`,
    `aPathMappedErrorPageSeesTheServletPathAndPathInfoOfItsLocation`,
    `anErrorPageRequestUrlEndsWithItsLocationPath` and
    `anErrorInsideAForwardGivesTheErrorPageItsLocationButTheOriginalErrorUri`.

## BUG-20261009-04 — decoded paths leak into dispatch URIs (query split, wrapper URIs)

- **Date**: 2026-10-09
- **Status**: FIXED (dispatch URIs are percent-encoded and a zero-argument async dispatch keeps its path and query apart, 363b082, cae4c77)
- **Module**: `foy-core` (`AsyncContextImpl.dispatch()`, `ForwardedRequest`, `IncludedRequest`, `AsyncDispatchRequest`)
- **Symptom**: (1) a zero-argument `AsyncContext.dispatch()` builds its target from the decoded
  canonical path; an encoded `%3F` in the request path decodes to `?`, which the dispatch then
  splits as a query string (Tomcat behaves the same). (2) `jakarta.servlet.include.request_uri`,
  the forwarded `getRequestURI()` and the async-dispatched `getRequestURI()` are built from the
  decoded dispatch path instead of a re-encoded URI.
- **Minimal reproduction**: servlet mapped `/a?b/*` (decoded), `GET /ctx/a%3Fb/x` → startAsync +
  `dispatch()` → resolves `/ctx/a` with query `b/x`. Forward to `/my file.txt` →
  `getRequestURI()` is `/ctx/my file.txt`, not `/ctx/my%20file.txt`.
- **Suspected cause**: dispatch paths are decoded context-relative paths (section 9.1.1); the
  wrappers concatenate them into the URI without percent-encoding, and the zero-argument dispatch
  passes a path through the string-based `dispatch(String)` API that splits on `?`.
- **Investigations**:
  - 2026-10-09 : found in the Task 4.5b review; not exercised by the TCK.
  - 2026-10-13 : fixed in 363b082. `RequestPaths.encodeUriPath` re-encodes the dispatch path in the
    request URI of `ForwardedRequest`, `AsyncDispatchRequest` and `ErrorDispatchRequest` and in
    `jakarta.servlet.include.request_uri`; `AsyncContextImpl` passes the path and the query apart and
    `DispatchResolver.resolve(path, query)` no longer splits the path; `canonicalDispatchPath` reads
    the target's decoded path. Pinned by `RequestPathsTest.encodesADecodedPathForARequestUri` /
    `encodingAPathIsIdempotent` and `RequestPathCanonicalisationTest.theForwardTargetRequestUriIsEncoded`,
    `theIncludeRequestUriAttributeIsEncoded`, `zeroArgumentAsyncDispatchKeepsADecodedQuestionMarkInThePath`
    and `zeroArgumentAsyncDispatchAfterAForwardUsesTheForwardTargetPath`.
  - 2026-10-13 : review follow-up in cae4c77. A lone or mismatched surrogate is encoded as U+FFFD
    instead of swallowing the next character as `?`. Pinned by
    `RequestPathsTest.surrogatePairsAreEncodedTogetherAndLoneSurrogatesAsReplacementCharacters` and
    `RequestPathCanonicalisationTest.anErrorPageRequestUriIsEncoded`,
    `anAsyncDispatchTargetReportsTheUrlOfItsOwnPath` and
    `zeroArgumentAsyncDispatchAfterANamedForwardUsesTheCallerPath`.

## BUG-20261009-05 — changeSessionId throws UnsupportedOperationException; HttpSessionIdListener ignored

- **Date**: 2026-10-09
- **Status**: FIXED (Phase 4 Task 4.7, `feat(core): changeSessionId, session expiry reaper, ...`)
- **Module**: `foy-core` (`HttpServletRequestImpl.changeSessionId`, `ListenerRegistry`)
- **Symptom**: `HttpServletRequest.changeSessionId()` answered 500 `UnsupportedOperationException:
  changeSessionId not implemented` (TCK `HttpSessionIdListenerTests.changeSessionIDTest1`,
  `HttpServletRequestWrapperTests.changeSessionIDTest1`); `ListenerRegistry.register` silently dropped
  `HttpSessionIdListener` instances.
- **Minimal reproduction**: a servlet calling `req.getSession(); req.changeSessionId()`.
- **Suspected cause**: not implemented (Phase 1 stub).
- **Investigations**:
  - 2026-10-09 : `SessionManager.changeSessionId` re-keys the session in the store
    (`SessionStore.rename`, a backward-compatible default method), keeps attributes and times,
    fires `sessionIdChanged` once; the bridge emits the new cookie (requested id != current id).
  - 2026-10-09 (Task 4.7 review, fix round 1) : race with invalidation/undeploy — the guard
    checked `isInvalidated()` only, so `sessionIdChanged` could fire on a session being destroyed
    and `rename` could re-insert a dead session under its new id. The change now runs under the
    session monitor (which every invalidation claim takes) and refuses a session whose
    invalidation started; the store removal of an invalidated session takes the same
    `renameLock` as the re-keying.

## BUG-20261009-06 — expired sessions dropped without sessionDestroyed; wrong last-accessed time

- **Date**: 2026-10-09
- **Status**: FIXED (Phase 4 Task 4.7, same commit)
- **Module**: `foy-core` (`SessionManager`, `HttpSessionImpl`)
- **Symptom**: (1) `SessionManager.find` removed an expired session from the store without firing
  `HttpSessionListener.sessionDestroyed` nor unbinding its attributes, and a session never asked for
  again was never expired (no reaper). (2) `invalidate()` unbound the attributes and marked the
  session invalid *before* `sessionDestroyed`, so a listener reading an attribute got an
  `IllegalStateException`. (3) `getLastAccessedTime()` returned the start of the current request
  instead of the previous request's time (TCK `HttpSessionTests.expireHttpSessionTest`:
  "indicates last accessed at … which is after it was last accessed").
- **Minimal reproduction**: (1) timeout 1 s, create a session holding an
  `HttpSessionBindingListener`, wait 2 s, request it → no `sessionDestroyed`/`valueUnbound`.
  (3) two requests on one session → the second sees its own start time.
- **Suspected cause**: lazy-only expiry with a bare `store.remove`; access time updated on lookup.
- **Investigations**:
  - 2026-10-09 : Tomcat semantics adopted: a request begins an access on lookup and ends it in the
    bridge after processing (async included); the end becomes the last-accessed time; a session in
    use is never expired. Expiry (lazy in `find`/`peek` and by a virtual-thread reaper, period
    `min(60 s, max(1 s, timeout / 2))`) fires `sessionDestroyed` while the session is still valid,
    then `valueUnbound`/`attributeRemoved`. Undeploy stops the reaper and invalidates every live
    session with its listeners (no persistence).

## BUG-20261009-07 — tracking modes not enforced on input; COOKIE-only default

- **Date**: 2026-10-09
- **Status**: FIXED (Phase 4 Task 4.7 fix round 1, `fix(core): ...`)
- **Module**: `foy-core` (`HttpServletRequestImpl.getRequestedSessionId`, `VidocqServletContext`)
- **Symptom**: a `;jsessionid=` path parameter resolved the session even when `URL` was not an
  effective tracking mode, and the session cookie did when `COOKIE` was not; the default modes
  were `{COOKIE}` only, so URL rewriting was off by default.
- **Minimal reproduction**: `<tracking-mode>COOKIE</tracking-mode>`, create a session, request
  `/ctx/x;jsessionid=<id>` without the cookie → the session is found.
- **Suspected cause**: the request read both sources unconditionally.
- **Investigations**:
  - 2026-10-09 : ruling — default `{COOKIE, URL}` (Tomcat; `SSL` never by default), each source
    read only when its mode is effective (section 7.1).
  - 2026-10-09 (fix round 2) : session fixation — with both a `;jsessionid=` and a session
    cookie, the URL id won; the cookie now wins when `COOKIE` is effective (Tomcat), the path
    parameter applies only without a session cookie.

## BUG-20261009-08 — HttpSessionTests.expireHttpSessionTest flaky: a request not calling getSession does not access the session

- **Date**: 2026-10-09
- **Status**: FIXED (Phase 4 Task 4.10, `fix(core): access the requested session on every request`)
- **Module**: `foy-core` (`ChappeServletBridge.handle`, `HttpServletRequestImpl`)
- **Symptom**: api `HttpSessionTests.expireHttpSessionTest` passed in some TCK runs and failed
  in others, in isolation too. The failure is in its `getLastAccessedTime` step, not the expiry:
  `Session created before 1791573543421 ... last accessed at 1791573543420 which is before
  creation` (`task49b-api.log`).
- **Minimal reproduction**: `./run-official-tck-servlet6.1.sh --no-install
  -Dtest=servlet.tck.api.jakarta_servlet_http.httpsession.HttpSessionTests` (intermittent);
  deterministic: `SessionCoreTest.aRequestCarryingTheSessionIdAccessesTheSessionWithoutGetSession`.
- **Suspected cause**: the test sets the max interval (request 1), records `t1` on the
  client, fetches the static `/index.html` with the session cookie, records `t2`, then asks for
  `t1 <= getLastAccessedTime() <= t2`, i.e. it expects the static request to be the last access
  (section 7.6: "accessed when a request that is part of the session is first handled"). Foy
  began an access only when the application called `getSession`, which the default servlet
  never does, so the last access stayed the end of request 1. That end is recorded before the
  response is written, so it is `< t1` unless the client read the reply within the same
  millisecond: pass or fail depended on timing.
- **Investigations**:
  - 2026-10-09 : javap of `HttpSessionTests`/`GetLastAccessedTime` (data only) confirmed the
    three-request sequence; failure message reproduced from the TCK log. Fix: the bridge calls
    `HttpServletRequestImpl.accessRequestedSession()` once the request is set up, before any
    filter or servlet, which resolves the requested session (`getSession(false)`, as Tomcat's
    `ALWAYS_ACCESS_SESSION`) so that every request carrying a valid id begins and ends an access
    (and keeps the session from expiring while it runs). 5 consecutive isolated TCK runs of
    `HttpSessionTests`: 25/25 each.

## BUG-20261009-09 — getServletConnection id not unique for the JVM lifetime; no HTTP/2 protocol request id

- **Date**: 2026-10-09
- **Status**: FIXED (8f781b5)
- **Module**: `foy-core` (`HttpServletRequestImpl.getServletConnection`, `getProtocolRequestId`); needs `chappe-api` `Request`
- **Symptom**: `getServletConnection().getConnectionId()` is the socket address pair
  (`remote-ip:port-local-ip:port`, `?-?` when Chappe gives no address): two connections that
  reuse the same ephemeral port get the same id, whereas the Javadoc requires an id unique for
  the lifetime of the JVM. `getProtocolRequestId()` is `""` for HTTP/2 instead of the stream id.
- **Minimal reproduction**: two sequential `Connection: close` requests from a client bound to
  the same local port → equal `getConnectionId()`; any HTTP/2 request → `getProtocolRequestId()`
  is `""`.
- **Suspected cause**: Chappe's `Request` API exposes neither a connection identity nor the
  HTTP/2 stream id (`Http2Stream` keeps it internal), so Foy cannot report them.
- **Investigations**:
  - 2026-10-09 (Phase 4 Task 4.10) : interim behaviour documented in the Javadoc. Chappe
    follow-up: add a per-connection id (e.g. a JVM-wide counter assigned on accept) and the HTTP/2
    stream id to `io.vidocq.chappe.api.Request`; Foy then maps them to `getConnectionId()`,
    `getProtocolConnectionId()` (HTTP/2: `""`, HTTP/3: the QUIC connection id) and
    `getProtocolRequestId()`. The chappe repository is not modified here.
  - 2026-10-14 (chappe CHAPPE-035) : Chappe's `Request` now exposes `connectionId()` and
    `streamId()`. Foy maps the connection id to `getServletConnection().getConnectionId()` (the
    address pair stays as fallback for a `Request` that carries none) and the stream id to
    `getProtocolRequestId()`. `getProtocol()` now reports `HTTP/2.0` on HTTP/2, as the Servlet
    Javadoc requires, and the trailer check on a declared `Content-Length` follows.

## BUG-20261009-10 — dispatch paths stripped of a context-path prefix they never carried

- **Date**: 2026-10-09
- **Status**: FIXED (2f7fcf0)
- **Module**: `foy-core` (`VidocqServletContext.getRequestDispatcher`, `ChappeServletBridge` async dispatch, `HttpServletRequestImpl.getRequestDispatcher`, `AsyncContextImpl.dispatch()`)
- **Symptom**: paths that are already context-relative were stripped of a leading copy of the
  context path with `startsWith`: in context `/app`, `getServletContext().getRequestDispatcher("/apple.jsp")`
  returned `null` (`"le.jsp"`); in context `/views`, a dispatcher for `/views/x.jsp` served `/x.jsp`;
  `AsyncContext.dispatch("/application/x")` answered an empty 200.
- **Minimal reproduction**: `ContainerGuardsEndToEndTest#aDispatchPathStartingLikeTheContextPathIsNotStripped`,
  `#aDispatchPathEqualToTheContextPathPrefixIsKept`, `#anAsyncDispatchPathIsContextRelative`.
- **Suspected cause**: `ServletRequest.getRequestDispatcher` prepended the context path and the
  servlet context stripped it again, a round trip that misfired on any path starting with the
  context path's characters.
- **Investigations**:
  - 2026-10-09 (Phase 4 final review) : every internal dispatch path is now context-relative; the
    request no longer prepends the context path, the strips and the dead `"/".equals` guards are
    removed, and the zero-argument `dispatch()` takes the canonical context-relative path.

## BUG-20261009-11 — chappe HTTP/1.1 writer truncates header chars to one byte (header injection)

- **Date**: 2026-10-09
- **Status**: FIXED in chappe (CHAPPE-008, commit `fix(http): validate response header fields everywhere`,
  branch `pr/ybl/chappe-008-014`); mitigated in foy by 2f7fcf0 before that
- **Module**: chappe `chappe-http` (`HttpResponseWriter.putAsciiString`)
- **Symptom**: `putAsciiString` casts each `char` of a header name or value to a `byte`, so a
  character above U+00FF loses its high byte: U+010D U+010A become CR LF on the wire, which lets
  a value such as `"/xčĊSet-Cookie: a=b"` inject a header line.
- **Minimal reproduction**: a Chappe handler answering `Response.builder().header("X", "ačĊSet-Cookie: a=b")`
  → the client receives a separate `Set-Cookie` header.
- **Suspected cause**: the writer assumes ASCII header text and never validates it.
- **Investigations**:
  - 2026-10-09 (Phase 4 final review) : foy now rejects CR, LF, NUL and chars above U+00FF at
    every header entry point (`IllegalArgumentException`) and percent-encodes redirect locations.
    Chappe follow-up: reject (or encode) non-Latin-1 and CR/LF/NUL characters in
    `HttpResponseWriter` itself. The chappe repository is not modified here.
  - 2026-10-12: fixed on the chappe side by CHAPPE-008. Header names must be tokens and values may
    hold only field-vchar, obs-text, SP and HTAB, checked in the API (`IllegalArgumentException`),
    in the HTTP/1.1 writer (500 and close) and in the HTTP/2 encoder (500).

## BUG-20261009-12 — dispatch query string decoded as UTF-8 regardless of the request encoding

- **Date**: 2026-10-09
- **Status**: CLOSED (by design: every query string is decoded as UTF-8, as the request's own; 418ba09)
- **Module**: `foy-core` (`ForwardedRequest`, `AsyncDispatchRequest` parameter merging)
- **Symptom**: the parameters of a dispatch query string (`getRequestDispatcher("/x?a=%E9")`,
  `AsyncContext.dispatch("/x?a=...")`) are always decoded as UTF-8, even when the request
  character encoding (`setCharacterEncoding`, `<request-character-encoding>`) is another charset.
- **Minimal reproduction**: request encoding `ISO-8859-1`, forward to `/x?a=%E9` → `getParameter("a")`
  is U+FFFD instead of `é`.
- **Suspected cause**: `ForwardedRequest` and `AsyncDispatchRequest` pass
  `StandardCharsets.UTF_8` to the decoder instead of the request's effective encoding.
- **Investigations**:
  - 2026-10-09 (Phase 4 final review) : found in review; not exercised by the TCK.
  - 2026-10-13 : closed by design. The request's own query string is decoded as UTF-8
    (`HttpServletRequestImpl`), so a dispatch query decoded with the request encoding would make one
    parameter name decode differently depending on the dispatch type. The request encoding applies to the
    form body only (documented in `usage.adoc`). Fixed the async parser: `AsyncDispatchRequest` now
    uses `DispatchParameters.View` like forward and include (a malformed escape skips the pair instead
    of throwing, target values precede the original ones), in 418ba09. Pinned by
    `RequestPathCanonicalisationTest#aMalformedEscapeInAnAsyncDispatchQueryIsSkipped` and
    `#asyncDispatchQueryParametersPrecedeTheOriginalOnes`.

## BUG-20261009-13 — resource metadata and openStream may describe different roots

- **Date**: 2026-10-09
- **Status**: FIXED — `openStream` now opens only the first root's file, the one `metadata`
  describes, and returns `null` when it cannot be opened instead of streaming the next root's file;
  pinned by `ClassPathResourceProviderTest.metadataAndStreamDescribeTheSameRoot`.
- **Module**: `foy-core` (`ClassPathResourceProvider.metadata` / `openStream`)
- **Symptom**: `metadata(path)` reports the first root holding a file at `path`, while
  `openStream(path)` falls through to the next root when opening the first one fails: the default
  servlet can then announce the length and last-modified time of one file and stream another.
- **Minimal reproduction**: two roots with `META-INF/resources/x.txt`, the first unreadable →
  `Content-Length` from the first, body from the second.
- **Suspected cause**: the two lookups iterate the roots independently.
- **Investigations**:
  - 2026-10-09 (Phase 4 final review) : found in review. Fix direction: one lookup returning the
    opened stream with its metadata.

## BUG-20261009-14 — session listeners invoked while session or manager locks are held

- **Date**: 2026-10-09
- **Status**: FIXED — `createNew` counts itself under a `ReentrantLock` and fires `sessionCreated`
  after releasing it (`close` sets `closed` at once and waits for the creations being announced);
  `changeSessionId` claims the change under the session monitor and fires `sessionIdChanged` outside
  it, an invalidation claimed meanwhile completing once the listener returned. Pinned by
  `SessionListenerLockingTest` (both scenarios blocked 2 s before the fix).
- **Module**: `foy-core` (`SessionManager.createNew`, `SessionManager.changeSessionId`, `HttpSessionImpl` invalidation)
- **Symptom**: `sessionCreated` runs under the manager's close read lock and `sessionIdChanged`
  under the session monitor; a listener that blocks or calls back into another session (or waits
  for another request on the same session) can stall undeploy or deadlock.
- **Minimal reproduction**: an `HttpSessionIdListener` that waits for another thread which calls
  `invalidate()` on the same session → both threads block.
- **Suspected cause**: the locks guarantee that a listener never sees a destroyed session and
  that no session is created after close, at the price of running application code under them.
- **Investigations**:
  - 2026-10-09 (Phase 4 final review) : found in review. Fix direction: claim the state change
    under the lock, fire the listener after releasing it, with a state flag replacing the lock.

## BUG-20261010-01 — the CDI request context is never active for a servlet request

- **Date**: 2026-10-10
- **Status**: FIXED (branch `feat/foy-request-scope-weld`, foy#18)
- **Module**: `foy-core`, `foy-chappe`
- **Symptom**: a `@RequestScoped` bean injected into a servlet fails on first use:
  `WELD-001303: No active contexts for scope type jakarta.enterprise.context.RequestScoped` under Weld,
  and the same under Vauban; no `@Initialized(RequestScoped.class)` event fires.
- **Minimal reproduction**: `foy-it-weld`, `WeldPortabilityTest.requestScopedBeanIsOnePerRequest`
  and `requestContextEventsFire` on `main`.
- **Suspected cause**: nothing in Foy activated the request context; a Servlet container must make it
  active during `service()` and the request listeners (CDI 4.1 §6.7.1). Every test used `@Dependent` or
  `@ApplicationScoped` beans only.
- **Fix**: `CdiRequestScopeListener` (foy-core) activates the context through
  `RequestContextController` and deactivates it at the end of the request, on the same thread;
  `FoyChappeBoot` registers it ahead of the application's request listeners
  (`ListenerRegistry.addFirst`) whenever a `BeanManager` is given. A `BeanManager` that cannot supply a
  controller leaves the request without a context, as before. The session context is still not activated
  (no portable API).

## BUG-20261010-02 — async timeout lets the pipeline thread and an async thread write the response concurrently

- **Date**: 2026-10-10
- **Status**: CLOSED — documented limit (maintainer decision 2026-11-29). The data race is FIXED (Task 5.6 + fix round 1); the residual gap below (threads the application manages itself) stays: Servlet 6.1 section 2.3.3.4 makes the thread safety of the response the application's duty, and refusing pooled application threads after a timeout or an error would break valid applications (tests merged in #887). Documented in `usage.adoc`, `reference.adoc` and `migration.adoc`
- **Module**: `foy-core` (`ChappeServletBridge.runPipeline`, `ServletOutputStreamImpl`, `ResponsePipe`)
- **Symptom**: after an `AsyncContext` timeout, `awaitAsyncIfStarted` returns while the async
  thread (`AsyncContext.start`) may still be writing. The pipeline thread then runs
  `finishBody()` → `ServletOutputStreamImpl.push()`/`ResponsePipe.write` while the async thread is
  inside `write()`/`push()` on the same unsynchronised buffer. `ResponsePipe` is single-producer.
  Possible effects: interleaved or lost body bytes, a corrupted `ByteArrayOutputStream` count, a
  body finished while the async thread still writes (its write then fails with
  "response body already ended"), or, when not yet committed, a buffered head sent while a late
  commit's `head.complete` returns false.
- **Minimal reproduction**: servlet calls `startAsync()`, `setTimeout(50)`, then
  `ac.start(() -> { for (;;) { out.write(block); out.flush(); } })` — the timeout fires while the
  async thread is writing; run repeatedly (race, not deterministic).
- **Suspected cause**: the Task 5.4 streaming model assumes one writer at a time, which the
  async-completion handshake guarantees except on the timeout path: `AsyncContextImpl.awaitCompletion`
  completes internally on timeout without waiting for (or fencing) the async thread.
- **Investigations**:
  - 2026-10-10 (Task 5.4 review, fix round 1) : found in review; not fixed in 5.4 by ruling —
    Task 5.6 (async lifecycle: timeout → error dispatch, onComplete at the end of the cycle) owns it.
    Fix direction: after a timeout, fence the response (writes from the stale async thread fail or
    are dropped) before the pipeline touches the stream, or serialise stream access.
  - 2026-10-10 (Task 5.6) : fixed with both. (1) One `ReentrantLock` in `ServletOutputStreamImpl`
    serialises write/flush/close/push/finish/reset/toByteArray; the response writer and
    `flushBuffer`/`finishBody` take it too (before the writer's monitor). `abort` aborts the pipe
    before taking the lock, so a writer blocked on a full pipe wakes up. (2) When an async cycle
    ends (complete, dispatch, timeout, error), `AsyncContextImpl.awaitCycleEnd` lets the pipeline
    thread claim the output (`HttpServletResponseImpl.claimOutput`) before any listener runs: from
    then on a write/flush/close from another thread fails with `IOException` (a stale loop stops);
    through the `PrintWriter` the characters are discarded and `checkError()` turns true. A new
    `startAsync` re-opens the output (`openOutput`). Tests: `ResponseOutputFenceTest`,
    `ServletAsyncEndToEndTest.lateAsyncWritesFailOnceTheTimeoutFired` and
    `aCommittedResponseTimingOutStopsTheStaleWriter` (writer looping past the timeout, latch-driven).
  - 2026-10-10 (Task 5.6 fix round 1) : (a) lock-order deadlock fixed: PrintWriter's println(x),
    printf and format hold the writer monitor before calling write(); `ResponseWriter` now overrides
    them to take the stream lock first, so the order is always stream lock → monitor (test
    `printlnOnOneThreadAndFlushBufferOnAnotherDoNotDeadlock`, hung 10 s before). (b) Per-cycle claim:
    `AsyncContext.start` registers its virtual thread before it runs; when a cycle ends those threads
    are retired for good (`claimOutput(cycleThreads)`), so a re-opened output (new `startAsync`)
    does not let them write again. (c) Every cycle, including one opened by an ASYNC target that then
    throws, ends in `ChappeServletBridge.runAsyncCycles` (claim, onError, container completion).
    (d) `finish`/`abort` are mutually exclusive (one `AtomicBoolean` claimed by compare-and-set).
    **Residual gap**: a thread the application created itself (its own executor, not
    `AsyncContext.start`) is refused from the end of its cycle only until a later cycle re-opens
    the output; it is not known to the container, so it cannot be retired. Memory safety holds
    (every output operation takes the lock); only the logical interleaving of bytes is the app's.
  - 2026-11-29 (branch `fix/foy-async-timeout-residual`) : the residual gap studied for a fix; none made, tests
    added. When the gap opens: a cycle ends while a thread of the application's own executor still writes, and a
    later `startAsync` on the same request opens the output again (a listener's `dispatch()` in `onTimeout` or
    `onError`, or the thread's own `dispatch()` followed by more writes). Without a new cycle nothing changes: the
    timeout's error dispatch cannot call `startAsync`, and the output stays claimed to the end of the request.
    Why the container cannot close it: it sees threads, not tasks. The stale task and the task of the new cycle
    hold the same response, stream and writer objects (a wrapper keeps them across an ASYNC dispatch), and a pool
    gives the same thread to both. Retiring by identity the threads that wrote during a cycle the container
    ended, tried on this branch and reverted, refuses a valid application: one pool thread writes in a cycle, the
    cycle times out, the listener dispatches, the target starts a new cycle and the same pool thread writes
    again. Both new tests failed with it (`IOException: the async cycle ended`). Retiring only a thread already
    refused once between the two cycles has the same flaw (the pool reuses it for the retry) and misses a writer
    that did not write in that short window. A virtual thread is no proof either
    (`Executors.newSingleThreadExecutor(Thread.ofVirtual().factory())`). Servlet 6.1 section 2.3.3.4 leaves this
    to the application: the response is not thread safe, and the developer serialises access to it.
    Tests: `ServletAsyncEndToEndTest.aPooledApplicationThreadWritesInTheCycleAfterATimeout` (the valid application
    a fix by identity breaks) and `ResponseOutputFenceTest.anApplicationThreadIsRefusedBetweenCyclesAndAdmittedByTheNextOne`
    (the gap as it stands). `usage.adoc` says when the gap opens and what to use instead (`AsyncContext.start`).
    Open question for the maintainer: close the entry as a documented limit (the application's duty by the
    specification), or accept refusing pooled threads after a timeout or an error.
  - 2026-11-29 (maintainer decision, branch `docs/foy-async-limit`) : closed as a documented limit. Foy does not
    refuse pooled application threads after a timeout or an error. `usage.adoc` (async section), `reference.adoc`
    (Servlet 6.1 API comparison, async row) and `migration.adoc` (streaming and async behaviour changes) state the
    limit and the advice: stop your own tasks before a dispatch, or run them with `AsyncContext.start`.

## BUG-20261010-03 — kept non-blocking bytes are sent blocking at the end of a cycle, with no Foy-side bound

- **Date**: 2026-10-10
- **Status**: FIXED (2026-12-26)
- **Module**: `foy-core` (`ServletOutputStreamImpl.endNonBlocking`, `ChappeServletBridge.finishBody`)
- **Symptom**: in non-blocking mode (`WriteListener`), a write the pipe cannot take is kept by
  the stream (at most one buffer plus one write). When the async cycle ends (complete, dispatch,
  timeout, error) with bytes still kept, the stream returns to blocking mode and `finishBody`
  sends them on the pipeline thread, blocking until the client reads them. A client that never
  reads holds the pipeline thread and the connection until chappe's write timeout closes the
  channel (`ServerConfig.writeTimeout`, 30 s per blocked write by default; never with a zero
  write timeout).
- **Minimal reproduction**: async servlet with a `WriteListener` writing until `isReady()` is
  `false`, then `complete()`; the client sends the request and never reads. The pipeline thread
  stays in `ResponsePipe.write` until the write timeout fires.
- **Suspected cause**: by design of Task 5.8 (blocking mode after the cycle keeps byte order and
  matches what blocking mode does anyway); the container has no write deadline of its own.
- **Investigations**:
  - 2026-10-10 (Task 5.8 review, deferred minor; recorded at the Phase 5 exit, Task 5.10) : fix
    direction — bound the end-of-cycle drain with a container deadline (abort the body, so chappe
    drops the connection) or rely on a mandatory non-zero chappe write timeout.
- **Fix** (2026-12-26): the end-of-cycle drain has a bound of its own,
  `io.vidocq.foy.async.drain-timeout` (30 s by default, `0` for none). `ResponsePipe.write` fails
  once the client took no byte for that long, and the body is aborted. Every byte taken starts the
  wait again. Regression tests: `ResponsePipeTest`, `ServletOutputStreamImplTest`,
  `ServletNonBlockingIoEndToEndTest#theDrainTimeoutGivesUpOnAClientThatStoppedReading`.

---

## BUG-20261010-04 — startAsync() accepted after upgrade(); a live body pump could race chappe's upgrade drain

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(core): close the upgrade gaps of the Phase 5 final review`)
- **Module**: `foy-core` (`HttpServletRequestImpl.startAsync`, `ChappeServletBridge.upgraded`)
- **Symptom**: `upgrade()` refused an async-started request, but `startAsync()` after `upgrade()`
  was accepted. A `ReadListener` set then started a body pump still alive when the bridge returned
  the `ConnectionUpgrade`: chappe drained the unread body while the pump read the same channel, and
  the connection was upgraded although body bytes went to the pump.
- **Minimal reproduction**: `ServletUpgradeEndToEndTest#startAsyncAfterUpgradeThrowsIse`
  (`async accepted` before the fix). Pump race (experiment, `startAsync` guard removed): a servlet
  calls `upgrade()`, `startAsync()`, sets a ReadListener on a `Content-Length: 10` body whose bytes
  arrive after the upgrade; without the hand-back the client got `101 Switching Protocols`.
- **Suspected cause**: missing mirror of the `upgrade()`-after-`startAsync()` guard; `upgraded()`
  only stopped the pump (`endNonBlockingIo`) without joining it.
- **Fix**: `startAsync()` throws `IllegalStateException` once an upgrade handler is set; `upgraded()`
  hands the body back (`handBackInput()`: interrupt + join a live pump) before returning the
  `ConnectionUpgrade`.

---

## BUG-20261010-05 — WebConnection.close() cut a non-blocking write still in flight

- **Date**: 2026-10-10
- **Status**: FIXED (commit `fix(core): close the upgrade gaps of the Phase 5 final review`)
- **Module**: `foy-core` (`WebConnectionImpl`, `UpgradedOutputStream`)
- **Symptom**: `out.write(lastFrame); wc.close();` from `onWritePossible` lost the last frame: the
  write runs on a writer thread and `close()` closed the connection under it.
- **Minimal reproduction**: `ServletUpgradeEndToEndTest#closeDeliversTheNonBlockingWriteInFlight`
  (0 of 4 MiB received before the fix).
- **Suspected cause**: close did not wait for the write in flight.
- **Fix**: the connection closes once the write in flight is done, waiting at most
  `WebConnectionImpl.CLOSE_WRITE_GRACE` (2 s); past it the connection closes anyway
  (`#closeAfterANonBlockingWriteIsBoundedOnAStalledPeer`).

## BUG-20261010-06 — upgrade() called during an ASYNC dispatch is silently dropped

- **Date**: 2026-10-10
- **Status**: FIXED (3abdaff, 0c03460 — upgrade() throws IllegalStateException outside the REQUEST dispatch the bridge reads)
- **Module**: `foy-core` (`HttpServletRequestImpl.upgrade`, `ChappeServletBridge`)
- **Symptom**: a servlet reached by `AsyncContext.dispatch()` that calls `upgrade(...)` gets no
  exception, the response switches to discard mode, and the client receives an empty plain HTTP
  response (possibly carrying the 101 status and `Upgrade` headers set by the application). The
  handler instance is never initialised nor destroyed.
- **Minimal reproduction**: servlet A calls `startAsync()` then `dispatch("/b")`; servlet B calls
  `setStatus(101)`, `setHeader("Upgrade", "x")`, `upgrade(Handler.class)`.
- **Suspected cause**: `upgrade()` only refuses when `isAsyncStarted()`, which is false during
  the ASYNC dispatch; the bridge reads `upgradeHandler()` only on the REQUEST exit, never after an
  async cycle.
- **Planned fix**: throw `IllegalStateException` from `upgrade()` when the dispatcher type is
  `ASYNC` (or whenever an async cycle exists), mirroring "upgrade() after startAsync()". No TCK
  test exercises this path.
- **Investigation 2026-10-13**: fixed with a dedicated `inAsyncDispatch` flag set by the bridge around both async-dispatch invocations (the dispatcher type is untouched). Pinned by `ServletUpgradeEndToEndTest.upgradeDuringAsyncDispatchThrowsIse`.
- **Investigation 2026-10-13 (final review)**: an error page dispatched after the REQUEST invocation
  (`maybeHandleError`) passed the async-only guard and lost its body to the same dropped upgrade. The
  guard is now a whitelist: the bridge sets a `volatile upgradable` flag only around the REQUEST
  invocation whose `upgradeHandler()` it reads (nested forwards and includes stay upgradable) and
  clears it in a `finally`; `upgrade()` throws `IllegalStateException` ("upgrade() outside the request
  dispatch") whenever the flag is down, so the `inAsyncDispatch` flag and its async-dispatch wrappers are
  gone. Pinned by `ServletUpgradeEndToEndTest.upgradeFromAnErrorPageThrowsIse` (and
  `upgradeDuringAsyncDispatchThrowsIse`).

## BUG-20261010-07 — no CDI context on AsyncContext.start() threads nor in AsyncListener.onComplete

- **Date**: 2026-10-10
- **Status**: FIXED — `onComplete` now fires before `requestDestroyed` (on the pipeline thread, contexts
  bound), and `AsyncContextImpl.start` runs the `Runnable` with the container's context listeners
  (`addFirst`/`registerFirst`, i.e. the CDI ones) bound on its thread through
  `ListenerRegistry.bindingContainerContexts`, with a request wrapper as the event's request so a listener
  keyed by request keeps the serving thread's state. The start thread shares the session and gets a request
  context of its own. The application's request listeners are not fired again. Pinned by
  `AsyncContainerContextsTest`.
- **Module**: `foy-core` (`AsyncContextImpl`, `ChappeServletBridge`)
- **Symptom**: a `@RequestScoped` or `@SessionScoped` bean used from the `Runnable` given to
  `AsyncContext.start()`, or from `AsyncListener.onComplete`, fails with `ContextNotActiveException`.
  Async dispatches are not affected: `ChappeServletBridge.runAsyncCycles` runs them on the pipeline
  thread, which keeps the contexts bound until `fireRequestDestroyed`. `onTimeout` and `onError` fire on
  the pipeline thread before `fireRequestDestroyed` (`AsyncContextImpl.awaitCycleEnd`), so the contexts
  are active there; `onComplete` fires after it (`lastCycle.endCycle()` in `ChappeServletBridge.handle`),
  so no context is active in `onComplete`; `onStartAsync` runs on the thread that calls `startAsync()`,
  without contexts when that is an `AsyncContext.start()` thread. The `SessionScoped` Javadoc requires the
  session context to be active when the container calls an `AsyncListener`.
- **Minimal reproduction**: under Weld (`foy-it-weld`), a servlet calls `startAsync()`, then
  `AsyncContext.start(() -> { requestScopedBean.ping(); ac.complete(); })`: the async thread gets
  `ContextNotActiveException`. Under Vauban the same holds for a `@SessionScoped` bean
  (`foy-cdi-vauban`); Vauban's request context is never active anyway (vauban#147).
- **Suspected cause**: the CDI contexts are bound per thread by the request listeners Foy registers
  first when given a `BeanManager` — `CdiRequestScopeListener` (foy#18, through
  `RequestContextController`) and the `CdiContextListeners` services (foy#21; on Vauban
  `VaubanWebContextsListener`, a `ThreadLocal` in `vauban-webcontexts`). They bind on the pipeline thread
  in `requestInitialized` and unbind in `requestDestroyed`. `AsyncContextImpl.start` runs the `Runnable`
  on a new virtual thread and propagates no context to it; `onComplete` runs after `requestDestroyed`.
- **Planned fix**: activate the contexts around the `Runnable` in `AsyncContextImpl.start` (needs a
  per-thread hook in the `CdiContextListeners` contract and a request context per thread), and fire
  `onComplete` before the request listeners are destroyed, or bind the contexts around it.

## BUG-20261010-08 — error pages run without the CDI request and session contexts

- **Date**: 2026-10-10
- **Status**: FIXED — on the mapped path `requestDestroyed` fires after `maybeHandleError` and after
  `onComplete`; a denial's error page runs before it; `rejected(...)` and the unmapped-path branch run their
  error page inside `requestInitialized`/`requestDestroyed`. Pinned by `RequestListenersAroundErrorPagesTest`;
  full official TCK run recorded in the commit.
- **Module**: `foy-core` (`ChappeServletBridge`)
- **Symptom**: an error page (a `<error-page>` location dispatched after an exception, after
  `sendError(...)`, or after an async timeout) runs with no CDI context driven by Foy's request
  listeners active: a `@RequestScoped` bean (Weld) or a `@SessionScoped` bean (Vauban) used there fails
  with `ContextNotActiveException`.
- **Minimal reproduction**: by code reading (not pinned by a test): a servlet calls `resp.sendError(404)`
  (or throws); a `<error-page>` maps that status (or exception) to a servlet that injects a
  `@RequestScoped` bean; under Weld (`foy-it-weld`) the error page fails with
  `ContextNotActiveException`. Requests that reach no listener at all have the same gap: the
  unmapped-path 404 branch and `rejected(...)` dispatch their error page without `fireRequestInitialized`.
- **Suspected cause**: on the mapped path, `ChappeServletBridge.handle` fires `requestDestroyed`
  (where `CdiRequestScopeListener` deactivates the request context and the `CdiContextListeners`
  listeners unbind the session) before `maybeHandleError` dispatches the error page; the async timeout's
  error page goes through the same `maybeHandleError`. The order dates from foy#18 (request listeners
  added before the CDI work); Tomcat fires request-destroyed after its error pages (`StandardHostValve`).
- **Planned fix**: fire `requestDestroyed` after the error handling (after `maybeHandleError`, still
  before `onComplete`), and initialise the request listeners around the unmapped-path error dispatch;
  needs a full official Servlet TCK run (`run-official-tck-servlet6.1.sh --all`) since every error
  dispatch changes order.

## BUG-20261011-03 — CLIENT-CERT authentication is not supported

- **Date**: 2026-10-11
- **Status**: FIXED (2026-10-12, branch `pr/ybl/foy-client-cert`, on chappe#29: TLS client
  authentication and `Request.tls()`). CLIENT-CERT authenticates the TLS client certificate through
  `IdentityStore.validate(X509Certificate[])`, and `foy-tck` serves the security wars that target it from
  an `https` Arquillian container: `spec.security.clientcert.ClientCertTests#clientCertTest` and
  `spec.security.clientcertanno.ClientCertAnnoTests#clientCertTest` now pass.
- **Module**: `foy-core` (`WebSecurity.authenticatorFor`, `DenyingAuthenticator`), chappe (TLS)
- **Symptom**: an application whose `login-config` says `<auth-method>CLIENT-CERT</auth-method>` gets
  `403` on every protected resource, whatever certificate the client presents; `login()` throws
  `ServletException`. The official TCK `spec.security.clientcert.ClientCertTests` and
  `spec.security.clientcertanno.ClientCertAnnoTests` (1 test each) fail.
- **Minimal reproduction**: any application with `auth-method` CLIENT-CERT and a
  `security-constraint` with an `auth-constraint`: a request to the constrained path answers `403`
  (a `WARNING` at deploy says the method is not supported).
- **Suspected cause**: not implemented by decision. It needs chappe TLS client authentication
  (requested or required `SSLEngine` client auth) and the peer certificate chain exposed to Foy
  (`jakarta.servlet.request.X509Certificate`), a certificate-to-identity mapping in the identity SPI,
  and an `https` Arquillian container in `foy-tck` for the two TCK tests.
- **Planned fix**: chappe exposes the peer certificates; Foy adds a CLIENT-CERT authenticator mapping
  the subject to an `Identity` through the store; `foy-tck` gets a TLS container.

## BUG-20261011-04 — SecFormTests.test2 and test2_anno need a JSP engine

- **Date**: 2026-10-11
- **Status**: FIXED (2026-10-18: `foy-tck` compiles the war's pages with Ibarra at deployment)
- **Module**: `foy-tck` (no Foy defect)
- **Symptom**: `servlet.tck.spec.security.secform.SecFormTests.test2` and `test2_anno` fail: after
  a failed login, the expected error page content is never produced.
- **Minimal reproduction**: run `./run-official-tck-servlet6.1.sh --no-install -Dtest=SecFormTests`:
  a failed `j_security_check` forwards to `form-error-page` `/error.jsp`, which lands on `*.jsp`; Foy
  has no JSP engine, so the page is not executed.
- **Suspected cause**: the TCK test application uses JSP pages for its login error page. FORM
  authentication itself behaves (the 23 other SecForm tests pass).
- **Planned fix**: run these tests, and the 3 JSP tests of `ServletContext40Tests`, with Ibarra
  (Jakarta Pages 4.0) plugged into Foy's JSP-engine SPI, through an optional `foy-tck` profile.
- **Investigations**:
  - 2026-10-14 : the SPI is delivered (`io.vidocq.foy.spi.jsp.JspEngine` in `foy-api`, discovered
    with `ServiceLoader` in the application layer), and Ibarra provides it in `ibarra-foy`. Two things
    still block the TCK run:
    - Ibarra serves only pages compiled at build time. Its runtime translation is milestone I9, and the
      TCK WARs ship JSP source.
    - The `foy-tck` Arquillian adapter deploys WARs on the class path, with no application layer, so
      it looks up no engine.
    The precompiling WAR adapter is Ibarra's milestone I8, and its TCK deployment model is open
    question 2 of Ibarra's `PLAN.md`. Decision: wait for I8, then reuse a WAR-precompiling adapter
    shared by Ibarra, or wait for I9; Foy then adds the `foy-tck` profile. Foy does not duplicate the
    adapter.
  - 2026-10-18 : Ibarra's I8 is complete (Pages TCK 682/682), but its adapter cannot be reused: it lives in
    `ibarra-tck`'s test sources, starts a modular host JVM, and refuses wars with Servlet annotations or
    initializers, which these TCK wars have. `foy-tck` reuses Ibarra's public `PagePrecompiler` instead
    (`WarPages`): when a war holds a page, a tag file or a tag library descriptor (its own or in a
    `WEB-INF/lib` jar), its pages are compiled at deployment into the module `foy.tck.pages`, and the
    harness hands Foy the engine (`IbarraJspEngine`) and the layer through the new
    `ServletTestHarness.Builder.jsp(ModuleLayer, JspEngine)`. The harness runs on the class path, so
    the layer's class loaders all end at the test class loader: the modules the pages require are
    resolved from their real descriptors in a parent layer defined to a relay loader that defines
    nothing, and the pages module reads the test loader's unnamed module. No profile is needed: Ibarra
    is a test dependency of `foy-tck`, which only builds under `-Ptck`. Result: `SecFormTests` 25/25,
    `ServletContext40Tests` 12/12, full suite 1707/1714, 7 skipped, 0 errors, no class regressed.
    `WarPagesTest` covers the detection, the layer and a served page.

## BUG-20261011-05 — case-sensitive constraint matching vs a case-insensitive file system

- **Date**: 2026-10-11
- **Status**: FIXED (a182b8b, e5bf01d — real-name case check in ClassPathResourceProvider and DefaultServlet)
- **Module**: `foy-core` (`ConstraintTable`, container default servlet, resource providers)
- **Symptom**: security constraints match url-patterns case-sensitively, as the specification
  requires, but a resource provider over a case-insensitive file system (macOS directory roots, Windows)
  serves `/STATIC/x` from the same file as `/static/x`. A `/static/*` constraint therefore does not
  protect `/STATIC/x`, which the default servlet serves: a bypass by case.
- **Minimal reproduction**: on macOS, deploy with a directory resource root holding
  `META-INF/resources/static/x.txt` and a `security-constraint` on `/static/*` with an `auth-constraint`;
  `GET /static/x.txt` answers `401`, while `GET /STATIC/x.txt` is expected to answer `200` with the
  file (by code reading and the Phase 6 preflight scan, S-11; not pinned by a test yet).
- **Suspected cause**: the constraint decision runs on the canonical request path, the file lookup is
  delegated to a file system that folds case.
- **Planned fix**: make the default servlet (or the resource provider) refuse a resource whose resolved
  real name differs in case from the request path (404), so the served path is always the matched one.
- **Investigation 2026-10-13**: fixed by `ResourcePaths.realNameMatches` (real name via `toRealPath(NOFOLLOW_LINKS)`),
  applied in `ClassPathResourceProvider.DirLoc.resolve` and `DefaultServlet.locate` (any `file:` provider).
  Pinned by `ClassPathResourceProviderTest.aPathThatDiffersInCaseFromTheRealNameIsMissing` and
  `WebSecurityEndToEndTest.aResourceRequestedWithAnotherCaseIsNotServedAroundAConstraint` (skipped on case-sensitive file systems).

## BUG-20261011-06 — CallbackSerializerTest.holdWaitsForTheRunningCallbackAndDefersTheQueuedOnes is flaky

- **Date**: 2026-10-11
- **Status**: FIXED (test only; the test now releases the first callback only once `hold()` took
  effect, through `CallbackSerializer.isHeld()`; reproduced deterministically by delaying the holder
  thread 300 ms, which fails the old test at the same assertion and passes the new one)
- **Module**: `foy-core` tests (`CallbackSerializerTest`)
- **Symptom**: the test failed once in three full `./mvnw -ntp clean install` runs, at line 108
  (`assertFalse(second.await(200, ms))` got `true`: the queued callback ran although `hold()` was
  expected to defer it). It passes on reruns.
- **Minimal reproduction**: run `./mvnw -ntp -pl foy-core test -Dtest=CallbackSerializerTest` in a
  loop under load; it fails now and then.
- **Suspected cause**: a race in the test, not in `CallbackSerializer`: the holder virtual thread is
  started and `proceed.countDown()` is called at once, so the first callback may end and the serializer
  start the second one before the holder thread has called `hold()`.
- **Planned fix**: release `proceed` only once the holder thread is blocked in `hold()` (wait for its
  state, or add a test hook signalling that `hold()` is waiting).

## BUG-20261011-07 — a security denial on the redirect or unmapped branch runs without request listeners

- **Date**: 2026-10-11
- **Status**: FIXED — the directory-redirect and unmapped-path branches run the security gate inside the
  request listeners. Pinned by `RequestListenersAroundErrorPagesTest.aDenialOnTheDirectoryRedirectRunsInsideTheRequestListeners`.
- **Module**: `foy-core` (`ChappeServletBridge.gate`)
- **Symptom**: on the directory-redirect branch of the default servlet and on the unmapped-path branch,
  `WebSecurity.admit` (and a FORM forward to the login page) runs before any `requestInitialized`: a
  login page reached through those branches has no CDI request or session context driven by Foy's
  request listeners.
- **Minimal reproduction**: by code reading: a FORM application whose login page injects a
  `@RequestScoped` bean, and a constraint on an unmapped path; a request to that path forwards to the
  login page outside the request listeners (same family as BUG-20261010-08).
- **Suspected cause**: those two branches never fire the request listeners; `gate` was added there to
  fail closed.
- **Planned fix**: fire the request listeners around those branches, or restrict them to mechanisms
  that do not forward (BASIC).

## BUG-20261011-08 — a fragment conflict on security-role-ref is silently resolved

- **Date**: 2026-10-11
- **Status**: FIXED (c2c421f — fragment role refs merged through MergeSlots.Keyed)
- **Module**: `foy-core` (`ComponentMerger.servlets`)
- **Symptom**: when two `web-fragment.xml` declare the same servlet with a `security-role-ref` of the
  same `role-name` but different `role-link`s, and `web.xml` does not reference that role-name, the
  first fragment in the ordering wins silently (`putIfAbsent`). Section 8.2.3 makes such a conflict an
  error that fails the deployment, as Foy already does for conflicting `init-param`s.
- **Minimal reproduction**: fragments A and B both declare servlet `s` with
  `<security-role-ref><role-name>MGR</role-name><role-link>admin</role-link>` (A) and
  `<role-link>user</role-link>` (B); deploy: it succeeds, and `isUserInRole("MGR")` in `s` follows A.
- **Suspected cause**: role refs from fragments are merged with `Map.putIfAbsent` instead of the
  `MergeSlots.Keyed` slot used for `init-param` (which records the source and reports a conflict).
- **Planned fix**: merge fragment role refs through a `Keyed<String>` per servlet (web.xml entries
  override, equal values from two fragments are not a conflict), and fail the deployment otherwise.
- **Investigation**: 2026-10-13, fixed on `pr/ybl/foy-security-batch`. Fragment role refs are merged through
  `MergeSlots.Keyed`; web.xml wins per role-name, equal values are not a conflict, and a disagreement fails the
  deployment. Pinned by `FragmentMergerTest.securityRoleRefConflictBetweenFragmentsFails`.

## BUG-20261011-09 — InMemoryIdentityStore digest encodes the password with Charset.encode

- **Date**: 2026-10-11
- **Status**: FIXED (392c400 — strict UTF-8 encoder into an exact-size wiped buffer)
- **Module**: `foy-core` (`InMemoryIdentityStore.digest`)
- **Symptom**: the password is encoded with `StandardCharsets.UTF_8.encode(CharBuffer)`, whose
  coding error action is REPLACE: two passwords differing only by lone (unpaired) surrogates encode to the
  same bytes (`?`), so they collide and either one authenticates. `Charset.encode` may also grow its
  output buffer, leaving an intermediate copy of the encoded password that is never wiped (only the
  final `ByteBuffer`'s array and the copied `byte[]` are), and the returned `ByteBuffer`'s backing array
  itself is not wiped.
- **Minimal reproduction**: register `"a\uD800"` and authenticate with `"a\uDC00"`: by code reading,
  both digest to SHA-256(salt + `a?`) and the login succeeds.
- **Suspected cause**: convenience encoder with REPLACE semantics and an internal buffer growth policy.
- **Planned fix**: use `UTF_8.newEncoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT)`
  into a `ByteBuffer` sized `maxBytesPerChar * length` (exact upper bound, no reallocation), refuse a
  password that does not encode (no identity), and wipe that buffer's backing array.
- **Investigation**: 2026-10-13, fixed on `pr/ybl/foy-security-batch`. `digest` now throws
  `IllegalArgumentException` on a password that is not valid UTF-16; `Builder.user` rejects it before
  registering anything; `validate` digests the decoy then refuses it. Pinned by
  `InMemoryIdentityStoreTest.aMalformedCandidateIsRefused` (and `aPasswordWithALoneSurrogateDoesNotDigest`,
  `aMalformedPasswordCannotBeRegistered`).

## BUG-20261011-10 — FoyVaubanBootstrap offers no way to configure an IdentityStore

- **Date**: 2026-10-11
- **Status**: FIXED (2026-10-11), on the Vidocq side by vidocq#222 (merged 2026-10-11, closes
  vidocq#220): the Vidocq Servlet extension passes an `IdentityStore` bean or the
  `vidocq.servlet.users.*` configuration to `FoyChappeBoot`. No merge commit exists (the PR was
  rebased onto vidocq `main`); its commits there are `a4c11687` (feat: configure Foy's identity
  store and transport rules) to `12518f83`. Found by code reading in the final Phase 6 review.
- **Module**: `foy-cdi-vauban` (`FoyVaubanBootstrap`)
- **Symptom**: the identity store is configured through `FoyChappeBoot` only; an application booted
  with `FoyVaubanBootstrap` (CDI) cannot pass an `IdentityStore`, so its security settings keep the
  default empty store and no BASIC, FORM or programmatic login can ever succeed: every protected
  resource answers 401 (or the login page / error page) for every credential.
- **Minimal reproduction**: boot through `FoyVaubanBootstrap` an application with a
  `security-constraint` and an `auth-constraint`; send valid-looking Basic credentials: `401`.
- **Suspected cause**: `SecuritySettings`/`identityStore` were wired into `FoyChappeBoot.Builder` in
  Phase 6, not into the Vauban bootstrap.
- **Planned fix**: accept an `IdentityStore` in the Vauban bootstrap builder, or resolve one as a CDI
  bean (an `IdentityStore` bean in the application), and pass it to the deploy options.

## BUG-20261011-11 — chappe drains an over-cap request body without bound

- **Date**: 2026-10-11
- **Status**: FIXED by chappe#28 (CHAPPE-020 chunked cap, CHAPPE-021 maxDrainSize); pinned by
  ChunkedBodyLimitEndToEndTest.anEndlessChunkedBodyIsCutOffAfterTheAnswer (found in Phase 7)
- **Module**: chappe (`chappe-http`, `HttpBodyReader.drain`); seen from `foy-core`
- **Symptom**: once `maxChunkedRequestBodySize` trips, Foy stops reading the body and answers, but
  chappe's `HttpBodyReader.drain` still reads the rest of a chunked body before the next request on
  the connection or its close. Memory stays bounded (the bytes are discarded), but the connection and
  its virtual thread are held for as long as the client keeps sending.
- **Minimal repro**: `ChunkedBodyLimitEndToEndTest` (`foy-core`) with an endless
  `HttpRequest.BodyPublishers.ofInputStream` publisher: Foy gives up at the cap, but the connection
  keeps reading the upload (found by code reading; no committed test, since such a test never ends).
- **Cause hypothesis**: chappe caps only `Content-Length` bodies (`ServerConfig.maxRequestSize`); a
  chunked body is drained to its end whatever its size.
- **Planned fix**: in chappe, cap chunked bodies at `maxRequestSize` and close the connection instead of
  draining past the cap.

## BUG-20261011-12 — the web.xml version is never the effective Servlet version

- **Date**: 2026-10-11
- **Status**: FIXED by the commit `fix(core): apply the web.xml version as the effective Servlet
  version` (branch `pr/ybl/effective-version`). Found by Vidocq: the official Servlet TCK on the
  assembled runtime, against Foy `main` `ee6c899` (vidocq#217).
- **Module**: `foy-core` (`DescriptorMerger`, `WebAppDescriptor`), seen through `foy-chappe`
  (`FoyChappeBoot.build`)
- **Symptom**: `ServletContext.getEffectiveMajorVersion()` / `getEffectiveMinorVersion()` always
  answer 6 and 1, whatever the `web-app/version` attribute. The official tests
  `ServletContext30Tests.getEffectiveMajorVersionTest` and `getEffectiveMinorVersionTest` (api and
  pluggability families) fail on the runtime: a `version="5.0"` web.xml expects 5 and 0.
- **Minimal repro**: `FoyChappeBootTest.webXmlVersionIsTheEffectiveVersion`.
- **Cause**: no product code called `WebAppModel.Builder.effectiveVersion`; only the foy-tck harness
  (`VidocqDeployableContainer`) did, so the in-reactor TCK passed and hid the gap.
- **Fix**: `DescriptorMerger` (the deploy path shared by `FoyChappeBoot` and the TCK harness) applies
  the effective descriptor's version. Fragments never change it (`FragmentMerger` keeps web.xml's), nor
  does `metadata-complete`. `WebAppDescriptor.version()` is now `null` when no version is declared (it
  was `"6.0"`), so an application without web.xml or without a version keeps the container version
  6.1. The harness override is removed, so the TCK guards the product path.

## BUG-20261222-51 — An IDE build of one class dropped the other components and the class index entries

- **Date**: 2026-12-22
- **Status**: FIXED (fix/processor-incremental-aggregates)
- **Severity**: medium (Eclipse and VS Code: the servlets, filters and listeners of the unchanged sources were found at
  run time only, and `@HandlesTypes` lost the unchanged classes)
- **Symptom**: an incremental build of the IDE rewrote `META-INF/services/io.vidocq.foy.spi.gen.WebComponent` and
  `META-INF/foy/class-index.list` with the classes of the recompiled sources only.
- **Minimal repro**: `IncrementalBuildTest.aBuildOfOneClassKeepsTheOthers` (compile two servlets and a plain class,
  then one servlet again over the same output: one component and one indexed class were left).
- **Cause**: `FoyWebComponentProcessor` and `ClassIndexWriter` wrote both files from the root elements of this
  compilation.
- **Fix**: both files merge their previous content. A companion stays while it and its class still resolve; a class of
  the previous index that this compilation did not see is indexed again from its class file, while it exists.
  `IncrementalBuildTest.aRemovedClassLeavesBothFiles` covers a removed source. Maven deletes the files before a
  compilation, so a full build writes the same files as before.

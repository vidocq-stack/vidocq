# vidocq-runtime-chappe-webserver-extension

HTTP engine foundation for Vidocq. Exposes a single attachment point — `ChappeMountPoint` — that other extensions (`vidocq-servlet-chappe-extension`, `vidocq-rest-chappe-extension`, ...) use to contribute their Chappe `Handler` instances.

One Chappe server (`fr.vidocq.chappe.api.Server`) is started per declared listener.

The settings of the listeners (ports, TLS, trusted proxies, limits, mounts) are read and checked by Chappe itself
(`ChappeSettings` and `ServerSettings` of `chappe-api`). The extension gives Chappe the keys of the application: a key
Chappe asks for is `vidocq.` followed by that key, except `listeners` and `listener.<name>.*`, which are
`vidocq.chappe.listeners` and `vidocq.chappe.listener.<name>.*` (`VidocqChappeSettings`).

## Lifecycle

| Phase | Extension | Priority | Action |
|---|---|---|---|
| configure | `ChappeEngineExtension` | 100 | installs `ChappeMountPoint` |
| onStart | contributors | 500–9 999 | call `mount(...)`, may `declareListener(...)` |
| onStart | `ChappeServerBootstrap` | 10 000 | starts one `Server` per listener, logs the address it bound |
| onStop | `ChappeServerBootstrap` | 10 000 | stops the servers |

## Usage from a contributor extension

```java
@Override
public void onStart(ExtensionContext ctx) {
    ChappeMountPoint mp = ChappeMountPoint.instance();
    mp.mount("/api", myHandler);
    // or: mp.router(ChappeListener.DEFAULT).get("/hello", h -> Response.ok("hi"));
}
```

## A listener of an extension's own

An extension that serves something apart from the application, such as the dev console, declares its
listener from its `onStart` (priority between 100 and 10 000), then mounts on it by name:

```java
@Override
public void onStart(ExtensionContext ctx) {
    ChappeMountPoint mp = ChappeMountPoint.instance();
    mp.declareListener(ChappeListener.http("dev", "127.0.0.1", 8888),
            new ListenerOptions(true, true, Duration.ofSeconds(1), this::bound));
    mp.router("dev").get("/api/snapshot", snapshot);
}
```

`ListenerOptions` (or `ListenerOptions.DEFAULTS`, which starts it like a configured listener):

| Option | Effect |
|---|---|
| `anyPortWhenTaken` | the port is in use: listen on a free port instead of failing the boot, with a WARNING naming both ports |
| `quiet` | the `Chappe listener '…' started on …` line is logged at DEBUG, for an extension that prints its own |
| `shutdownGracePeriod` | how long stopping the server waits for the requests in flight; `null` keeps Chappe's 30 s. An HTTP/2 stream that does not end on its own (Server-Sent Events, a handler that waits) holds the stop for the whole period, and the stop may take up to twice it |
| `onBound` | called on the boot thread once the server listens, with the address it bound; it cannot mount any more, and an exception it throws is logged, never fatal |

A name has one owner. The extension's listeners start first, then the configuration's, and
`vidocq.chappe.listeners` must not list a name an extension declared: the boot fails with
`listener 'dev' is declared by an extension (DevConsoleExtension); remove it from vidocq.chappe.listeners`.
The listener named `default` is always the application's.

Every listener logs the address it bound, not the one it was given: `port=0` prints the real port. A
wildcard host reads `localhost`, an IPv6 address is bracketed (`http://[::1]:8888/`), and
`ChappeListener.httpUrl(InetSocketAddress)` builds the same URL from the address `onBound` receives.

## Configuration

| Key | Default | Description |
|---|---|---|
| `vidocq.chappe.listeners` | `default` | CSV list of listeners |
| `vidocq.chappe.listener.<name>.host` | `0.0.0.0` | listening host |
| `vidocq.chappe.listener.<name>.port` | `8080` (for `default`) | listening port |
| `vidocq.http.host` | `0.0.0.0` | alias for `vidocq.chappe.listener.default.host` |
| `vidocq.http.port` | `8080` | alias for `vidocq.chappe.listener.default.port` |

The `vidocq.http.*` aliases address the listener named `default` only — the more discoverable
names, used by the CLI (`vidocq run --port`), by every scaffolded `vidocq.properties` and by the
reference documentation. The explicit `vidocq.chappe.listener.default.*` key always wins, and a
listener other than `default` must declare its own port.

Multi-listener:

```properties
vidocq.chappe.listeners=default,admin
vidocq.chappe.listener.default.port=8080
vidocq.chappe.listener.admin.host=127.0.0.1
vidocq.chappe.listener.admin.port=9090
```

HTTPS (Vidocq/vidocq#872): the server's key material starts the `https` listener, which serves the mounts of
`default` over TLS, HTTP/2 by ALPN included. Every key is in the runtime reference, *MicroProfile Config keys*.

```properties
vidocq.https.port=8443
vidocq.tls.cert=/etc/myapp/tls/server.crt
vidocq.tls.key=/etc/myapp/tls/server.key
# or: vidocq.tls.key-store=/etc/myapp/tls/server.p12 and vidocq.tls.key-store-password
# a store of several key entries: vidocq.tls.key-alias
# client certificates: vidocq.tls.client-auth=request|required and vidocq.tls.trust-cert (or vidocq.tls.trust-store)
# plain HTTP next to it: vidocq.http.insecure-requests=enabled (default) | redirect (308 to HTTPS) | disabled
# vidocq.tls.protocols (TLSv1.3,TLSv1.2 when unset) and vidocq.tls.cipher-suites (the JDK's when unset)
# HSTS (Vidocq/vidocq#880), off when unset: vidocq.https.hsts.max-age=P365D (an ISO-8601 duration),
# vidocq.https.hsts.include-sub-domains=true, vidocq.https.hsts.preload=true (needs both of the others, a year at least)
```

HSTS adds `Strict-Transport-Security` to every response of a TLS listener, never over plain HTTP, and leaves alone the
one an application set; a named TLS listener has its own keys, `vidocq.chappe.listener.<name>.hsts.*`.

Behind a reverse proxy (Vidocq/vidocq#884): `vidocq.http.proxy.trusted=10.0.0.0/8, ::1` names the proxies, addresses
and CIDR ranges, whose forwarding headers are read, `Forwarded` (RFC 7239) by default, `X-Forwarded-For`, `-Proto`,
`-Host` and `-Port` with `vidocq.http.proxy.headers=x-forwarded`. `ForwardedRequests` then hands the router each
request as its client sent it to the first trusted proxy (scheme, remote address, `Host`), so every mount reads the
same, an open WebSocket included. Nobody is trusted by default; a request of any other peer is served without these headers. A named listener
has its own keys, `vidocq.chappe.listener.<name>.proxy.*`.

Limits of every listener, each on its own (Chappe's defaults when unset):

```properties
# the most connections a listener handles at once; at the limit new clients wait in the backlog; -1 for no limit
vidocq.http.max-connections=10000
# the most connections one client address (IPv4 address, IPv6 /64) holds; past it they are closed; -1 for no limit
# (the proxies a listener trusts, vidocq.http.proxy.trusted, are exempt)
vidocq.http.max-connections-per-address=1000
# how long a gRPC call over HTTP/2 may wait for its client while no data moves on its stream; PT0S for no bound
vidocq.http.stream-idle-timeout=PT5M
# the most files a listener's server holds open at once to send them (static files of a mount); a request past it
# gets 503; each HTTP/2 connection also holds 16 at most; -1 for no limit
vidocq.http.max-open-files=256
# the HTTP/2 receive window of a connection, in bytes: the request body a client may send on all its streams before
# the application reads it (1 MiB, Jetty's default); 65535 to 2147483647, at least the stream window
vidocq.http.http2-connection-window=1048576
# the HTTP/2 receive window of a stream, in bytes, announced as SETTINGS_INITIAL_WINDOW_SIZE (512 KiB, Jetty's
# default); 65535 to 2147483647, at most the connection window (262140 and 65535 are the previous defaults)
vidocq.http.http2-stream-window=524288
```

A listener of `vidocq.chappe.listeners` speaks TLS with key material of its own (Vidocq/vidocq#877): the same keys
under `vidocq.chappe.listener.<name>.tls.`. It takes nothing from `vidocq.tls.*`, and the `default` listener takes
none of these keys.

```properties
vidocq.chappe.listeners=default,admin
vidocq.chappe.listener.admin.port=9443
vidocq.chappe.listener.admin.tls.cert=/etc/myapp/tls/admin.crt
vidocq.chappe.listener.admin.tls.key=/etc/myapp/tls/admin.key
```

`ChappeMountPoint.instance().boundPort("https")` gives the port a listener bound, `vidocq.https.port=0` included: the
Servlet extension redirects a `CONFIDENTIAL` constraint there (Vidocq/vidocq#877).

## Limitations (current milestone)

- A listener an extension declares speaks plain HTTP: TLS is for the `https` listener and the listeners of
  `vidocq.chappe.listeners`.
- `ChappeMountPoint` accessible via a static holder — a CDI `@Produces` exposure will be added later without breaking the API.

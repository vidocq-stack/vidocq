# Vidocq Runtime — Threat model

> Status: **v1, 2026-12-24.** Reviewed against the code after the internal audit (#277); still reviewed and updated
> at every release. The external audit (#278) comes after 1.0.0, in 1.0.x. Tracking issue: #276. Facts below cite the
> documentation or the bug files they come from; a mitigation that is not verified in code says so.

## 1. Scope

The Vidocq runtime as an application gets it: the runtime core and its extensions, and the
bricks that face the network or untrusted input.

| Brick | Role | Untrusted input it handles |
|---|---|---|
| Chappe | HTTP/1.1, HTTP/2, TLS, WebSocket, gRPC server | every byte from the network |
| Foy | Servlet 6.1 container | requests, sessions, multipart, `web.xml` and fragments, static resources |
| Cassini | Jakarta REST 4.0 | requests, entity bodies (through Champollion and providers) |
| Ibarra | Jakarta Pages 4.0 | request data rendered in pages (pages are compiled at build time) |
| Peano | Expression Language 6.0 | expressions over request data |
| Champollion | JSON-P, JSON-B | JSON bodies |
| Cervantes | MicroProfile JWT | bearer tokens |
| Mansart | Jakarta Data, pool, transactions | query parameters reaching SQL |
| Runtime core | boot, configuration, dev console, packaging | configuration sources, the dev console (dev only) |

Out of scope: the build tooling (Maven plugins, annotation processors), which runs on
the build machine; the documentation sites; the CI infrastructure (see §6, supply chain).

## 2. Assets

- **Availability** of the application: threads, memory, file descriptors, connections.
- **Confidentiality and integrity** of the application's data and of its users' sessions.
- **Identity**: authenticated principals (FORM, BASIC, CLIENT-CERT, JWT), their roles.
- **Secrets** in configuration: keys, database credentials, passwords.
- **The artifacts we publish** on Maven Central, and their users.

## 3. Trust boundaries and attackers

1. **The network** → Chappe. Attacker: any client, unauthenticated, possibly many (DoS).
2. **Authenticated clients** → the application. Attacker: a user trying to escalate, or to
   reach another user's data or session.
3. **Application code and configuration** → the runtime. Trusted, but mistakes are likely:
   safe defaults matter.
4. **Dependencies and build** → the published artifacts. Attacker: a compromised dependency
   or build step (supply chain).

## 4. Threats and current mitigations (STRIDE)

Coverage-guided fuzzing (Jazzer) runs every night (#271, `.forgejo/workflows/fuzz-nightly.yml`, targets in each
`*-fuzz/targets.txt`): Chappe (HTTP/1.1 request heads, chunked bodies, HTTP/2 frames, HPACK, WebSocket and gRPC
frames, the TLS handshake), Champollion (JSON-P, JSON-B, JSON Patch, Protobuf), Foy (multipart, `web.xml` and
fragments, cookies, request paths, parameters, ranges, BASIC credentials), Mansart (JDQL), Cervantes (JWS, JWE, JWKS),
Ravel (configuration sources and expressions), and the clients of Cyrano and Humboldt.

### 4.1 Denial of service (network → Chappe, Foy)

| Threat | Mitigation today | Source | Gap |
|---|---|---|---|
| Slow or stalled clients (slowloris), handshakes that never end | `idleTimeout` 60 s, bounding the whole TLS handshake too; `readTimeout` 30 s per body read; `writeTimeout` 30 s per write | chappe `reference.adoc` (CHAPPE-028) | only two slowloris tests; no chaos suite (#273) |
| Oversized headers and bodies | `maxHeaderSize` 8 KiB (431); 100 header fields; request target 8 KiB (414); `maxRequestSize` 10 MiB (413); `maxDrainSize` 1 MiB; Foy `maxChunkedRequestBodySize`, `maxFormBodySize`, `maxMultipartParts`, `maxMultipartPartHeaderSize`, `maxMultipartPartHeaders` 16, `maxParameterCount` 1000 (400); parsers fuzzed nightly | chappe and foy `reference.adoc`, #271 | — |
| HTTP/2 abuse (stream floods, Rapid Reset, HPACK bombs, large header blocks) | header block and decoded list bounds with `GOAWAY(ENHANCE_YOUR_CALM)`; HPACK table bounded; per-stream flow control; 100 concurrent streams, a reset budget and a budget of frames that serve no request; frame and HPACK decoders fuzzed nightly | chappe `reference.adoc` (RFC 9113 §10.5, HTTP/2 stream resets), #271 | — |
| Unbounded buffering in non-blocking I/O | none: bytes still waiting at the end of a cycle are sent in blocking mode, bounded only by `writeTimeout` | foy BUG-20261010-03 (open, documented limit) | to fix or bound (#273) |
| Thread exhaustion, connection floods | one virtual thread per connection; `maxConnections` 10,000 and `maxConnectionsPerAddress` 1,000 by default | chappe design, `ServerConfig` | behaviour at the connection ceiling not covered by a chaos test (#273) |

### 4.2 Tampering and injection

| Threat | Mitigation today | Source | Gap |
|---|---|---|---|
| Response header injection (CR/LF, non-Latin-1) | header names and values validated; invalid ones throw or answer 500; the message never echoes the value | chappe CHAPPE-008, cassini#58 | — |
| HTTP/2 malformed responses | connection-specific fields dropped, values trimmed | chappe CHAPPE-018 | — |
| XML external entities in `web.xml` | the DOCTYPE is parsed, never resolved; entity references refused; descriptors and fragments fuzzed nightly | foy `usage.adoc` (legacy descriptors), #271 | — |
| Path traversal in static resources | normalised paths; case check against the real name | foy BUG-20261011-05 (fixed) | case folding on Linux case-insensitive mounts: foy BUG-20261013-01, documented limit |
| SQL injection through Jakarta Data | every value is bound through a `PreparedStatement`; a sort names an attribute of the entity or is refused, never reaching the SQL as text; generated (build-time) repositories apply and check the caller's sorts too | mansart-data-tests `RequestValuesNeverChangeTheSqlTest` (#1383), mansart BUG-20261224-56 | — |
| Expression injection | pages are compiled at build time; expressions come from the page source, never from requests; code that builds an expression from request text is the application's duty, documented | peano `getting-started.adoc#expression-injection`, ibarra `vidocq-extension.adoc` (#1382) | — |
| Cross-site scripting | EL output is not escaped by default, as in the spec; the escaping duty is documented (`c:out`, `fn:escapeXml`) | Pages 4.0, ibarra `vidocq-extension.adoc` (#1382) | an application duty |

### 4.3 Spoofing and elevation of privilege

| Threat | Mitigation today | Source | Gap |
|---|---|---|---|
| Session fixation | session id rotated at login | foy `whats-new.adoc` (FORM login) | — |
| Credential storage | `vidocq.servlet.users.<name>.password` is a plaintext configuration key, for development and tests; Foy compares in constant time and does the same work, against a decoy, for an unknown user; production uses an `IdentityStore` bean; Kerckhoffs's `Pbkdf2PasswordHash` defaults to 2048 iterations, as the specification gives, and its documentation advises raising it (OWASP: 600,000 or more) | foy `configuration.adoc`, `InMemoryIdentityStore`; kerckhoffs `configuration.adoc` | Kerckhoffs's database and LDAP identity store definitions come with K4 (kerckhoffs `PLAN.md`) |
| TLS renegotiation changing the client certificate | renegotiation refused | chappe `SslHandler` | — |
| Client certificate handshake stall | handshake unwraps buffered records before reading | chappe CHAPPE-036 | — |
| JWT validation | RS and ES algorithms only (`none` and HMAC refused); the key family must match; the exact algorithm when `mp.jwt.verify.publickey.algorithm` is set, only RS256 and ES256 when unset; `crit` refused; signature verified before the payload is parsed; a JWKS over `http` refused off the loopback, its fetch bounded; clock skew 60 s; RSA keys under 2048 bits accepted, as MicroProfile JWT requires, with a warning; MicroProfile JWT TCK 206/206 | cervantes BUG-20261224-52, BUG-20261224-53, BUG-20261221-49 | none beyond the external audit (#278) |
| Security constraints bypass | `<security-constraint>` and `@ServletSecurity` enforced before filters; Servlet TCK security tests 59/59 | foy `TCK.md` | — |

### 4.4 Information disclosure

| Threat | Mitigation today | Source | Gap |
|---|---|---|---|
| Stack traces or exception messages in responses | error paths of Chappe, Foy, Cassini, Humboldt, Ibarra and the runtime reviewed (#277): a bare status, no message, no stack trace; the log names the exception class only | cassini#58 (JDK HTTP adapter), Chappe adapter (cassini#56), #277 | — |
| Dev console exposed in production | active only in a dev launch; listens on `127.0.0.1` by default; outside a dev launch, a console on a host that is not a loopback one fails the boot, unless `vidocq.devconsole.allow-network-outside-dev=true` (BUG-20261224-54) | `DevConsoleProbe`, `DevConsoleExtension`, `dev-console.adoc` | the opt-in, once set, serves the read-only page to the network without authentication (`VIDOCQ-DEVC-001` and `VIDOCQ-DEVC-002` still warn) |
| Dev console actions (committed SQL included) run by a peer of the network | on a non-loopback `vidocq.devconsole.host`, the snapshot carries no token: actions are off until `vidocq.devconsole.secret` is set, then need it (`VIDOCQ-DEVC-002` says so) | ADR 0001 amendment 3, `dev-console.adoc` | the console speaks plain HTTP: the secret crosses the network in clear; no attempt limit beyond the secret's strength, and `VIDOCQ-DEVC-006` logs each origin and reason once per boot (64 at most), so repeated guesses soon go unlogged; a reverse proxy or port forwarder on the machine in front of a loopback console makes its clients local, and they read the token; a configured host name that resolves to the loopback counts as the network (actions off, no `VIDOCQ-DEVC-002`) |
| Secrets in logs | values masked by key name (`SecretValues`); the user info of a JDBC URL kept out of spans and migration texts, and the URL and its password out of the pool's messages; a configuration value that does not convert is never quoted: the error names the key and the type | runtime `SecretValues`, BUG-20261215-10; mansart pool; ravel BUG-20261224-55 | open in ravel BUG-20261224-55: the exception of an implicit type's factory and of an application converter pass as they are; `resolveTemplate` quotes an unterminated `${`; the converters `ravel-processor` generates still quote the value (in progress) |
| JSP source served as text | never served: without a page engine, `*.jsp` answers 500 (`NoPageEngineServlet`); the default servlet answers 404 for `.jsp`, `.jspx` and `.jspf`, `META-INF/resources` included | foy `PageSourceWithoutEngineTest`, `PageSourceNeverServedTest` | — |

### 4.5 Repudiation

Decided (#277, ADR 0002, `docs/adr/0002-security-audit-log.md`): one `System.Logger`, `io.vidocq.security.audit`,
writes a `key=value` line for each login and failed login (Foy, Kerckhoffs's built-in mechanisms), logout and request
a constraint refuses (Foy), bearer token accepted or refused (Cervantes) and dev console action refused. It never
holds a password, a token or a body, and its values are escaped. Routing it, keeping it and protecting the file are
the operator's. Not covered: an application's own authentication mechanism, and the authorization decisions of its
code.

## 5. Defaults that must be safe in production

Verified in the internal audit (#277):

| Default | Value | Source |
|---|---|---|
| TLS protocols and cipher suites | TLS 1.3 and 1.2 only; the JDK's default suites | chappe `TlsMaterial` |
| HSTS | opt-in, `vidocq.https.hsts.max-age`; documented as a production step | chappe `https.adoc` |
| Session cookie | `HttpOnly`; `Secure` on a secure request; `SameSite=Lax` unless the application sets one | foy `ChappeServletBridge`, `VidocqSessionCookieConfig` |
| Session timeout | 30 minutes by default (the examples set 15) | foy `configuration.adoc` |
| Dev console | off outside a dev launch (`vidocq.devconsole.enabled=auto`); loopback by default; refused on the network outside dev | `DevConsoleProbe`, BUG-20261224-54 |
| Error pages | a bare status, without detail | §4.4 |
| Request limits | on by default: body 10 MiB, header section 8 KiB, request target 8 KiB, 100 header fields, 10,000 connections and 1,000 per address, HTTP/2 reset and control frame budgets | chappe `ServerConfig`, `reference.adoc` |
| Default credentials | none outside dev: only the PostgreSQL dev service has a fixed password (the Keycloak one draws its own) | runtime dev services |

## 6. Supply chain

In place, and blocking:

- Releases and commits are GPG-signed; CI governance checks (CLA, DCO, signatures).
- Dependency scanning (#269): OSV-Scanner on the SBOM of what ships fails a pull request and the nightly on any known
  vulnerability; on the build tooling, on a HIGH or CRITICAL one with a fix, with a versioned allowlist where each
  entry has its reason and an expiry date (`osv-scanner-tooling.toml`); the SBOMs of the released versions are scanned
  with OSV once a day (`sbom-scan.yml`); Trivy scans the images of the runtime examples every night (blocking).
- Code scanning: OpenGrep and Error Prone in every SonarQube analysis (`sonar-analysis` of Vidocq/ci; `QUALITY.md`
  of Vidocq/vidocq-workspace).
- A CycloneDX SBOM per release (#270); `SECURITY.md` and a vulnerability process (#268).

The rule "zero external dependency in what we ship" keeps the runtime's own dependency surface to the Jakarta and
MicroProfile APIs.

## Internal audit (#277)

- **Method:** a code review of every network-facing brick and of the runtime, AI-assisted, each candidate checked by
  an independent reviewer; the nightly fuzzing (#271); DAST with OWASP ZAP every night against Chappe and Foy.
- **Result:** the flaws it found are fixed; their details are published with the release, on the Security page. The
  checks of this threat model are closed by #1379 (JWT algorithms and keys), #1380 (dev console outside dev), #1382
  (the duties left to the application), #1383 (SQL injection tests), #1384 (configuration values out of conversion
  errors) and #1385 (the security audit log).

## 7. External audit — proposed scope (#278)

- **Targets:** Chappe (HTTP/1.1, HTTP/2, TLS), Foy (request handling, sessions, security
  constraints, multipart, static resources), Cassini (entity handling), Cervantes (JWT),
  the runtime defaults (§5).
- **Method:** source review of the targets above and a penetration test of a reference
  deployment (REST + Servlet + JSP + Data, behind TLS), with this document as the starting
  point.
- **Out of scope:** build tooling, documentation sites, CI infrastructure, the application
  code of the examples beyond the reference deployment.
- **Time box:** to agree with the vendor; the internal audit and the fuzzing campaign run
  first, so the external audit does not spend its time on what tooling finds.
- **Deliverables:** a report with severities, a retest of the fixes, a public summary.

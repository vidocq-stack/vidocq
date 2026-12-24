# ADR 0002 — A security audit log

* Status: Accepted
* Date: 2026-12-24
* Deciders: Yann Blazart
* Issue: Vidocq/vidocq#277

## Context

The threat model (`vidocq-runtime/THREAT-MODEL.md`, section 4.5 "Repudiation") left one question open: nothing records
who logged in, who failed to, who logged out, which request a security constraint refused, which bearer token was
refused and why. An operator who suspects an account was guessed, or a token replayed, has nothing to read, and a
user can deny an action nobody can show he authenticated for. 1.0.0-RC1 ships an answer.

What exists today is scattered and deliberately quiet: Foy logs a failing identity store at WARNING with its class
only; Cervantes logs a refused token at DEBUG (a client decides how often it is refused, and an expired token is
normal operation); the dev console logs `VIDOCQ-DEVC-006` once per origin and reason. None of these is meant to be
read as a record of events.

## Decision

### One logger, `System.Logger` only

Every security event goes to one `System.Logger` named **`io.vidocq.security.audit`**. Nothing else: no new
dependency, no Vidocq API, no file written by Vidocq. `System.Logger` goes wherever the application routes JDK
logging (`java.util.logging` by default, or SLF4J and Log4j through the `System.LoggerFinder` they provide), so the
audit lines can be sent to their own file, a collector or nowhere with the configuration the application already has.

### Events

| Event | Outcome | Written by | When |
|---|---|---|---|
| `login` | `success` / `failure` | Foy (FORM, BASIC, CLIENT-CERT, `HttpServletRequest.login`), Kerckhoffs (built-in BASIC and FORM mechanisms) | an identity store answered for a credential the request carried |
| `logout` | `success` | Foy | `HttpServletRequest.logout()` cleared a caller |
| `access` | `denied` | Foy | a security constraint, the access control policy or a transport guarantee refused the request with `403` |
| `token` | `success` / `failure` | Cervantes | the authentication filter accepted or refused a bearer token |
| `devconsole.action` | `denied` | the dev console | an action request was refused for its origin or its credential |

* A stateless mechanism authenticates every request: one BASIC, CLIENT-CERT or bearer-token request is one `login` or
  `token` event. A FORM caller restored from its session is no event, its login was.
* A request that carries no credential and is asked for one (a `401` challenge, a forward to the login page) is no
  event: it is how a browser starts a login.
* A login posted to `j_security_check` from another site is a `login` `failure`, reason `cross-site`, without a user
  name: the form is not read.
* A mechanism of the application (a custom `HttpAuthenticationMechanism`) writes its own logins: Kerckhoffs never
  sees its credential. Foy still writes the logout and the denials of such an application.
* The dev console writes every refusal, where `VIDOCQ-DEVC-006` keeps its once-per-origin rule: one line per guess of
  the secret is what an operator needs to see a guess.

### One line per event, stable `key=value`

```
event=login outcome=failure mechanism=FORM user=alice remote=203.0.113.7 uri=/shop/j_security_check reason=invalid-credentials
```

Seven fields, always all seven, always in this order: `event`, `outcome`, `mechanism`, `user`, `remote`, `uri`,
`reason`. A field without a value is `-`.

* `mechanism`: the `getAuthType()` of the mechanism (`BASIC`, `FORM`, `CLIENT_CERT`), `MP-JWT` for Cervantes, the
  dev console's access (`token`, `secret`, `off`); `-` for an anonymous denial.
* `user`: the caller's name on a success, a logout and a denial of an authenticated caller; on a failure, the name
  the client gave (BASIC and FORM user name, the subject of a refused client certificate), which is the client's and
  never proven; `-` when none was given or it is not known (a refused token: its claims are not trusted).
* `remote`: `getRemoteAddr()`, after Chappe's trusted-proxy rules. A JAX-RS filter sees no remote address: Cervantes
  writes `-`; the access log of the same request gives it.
* `uri`: the request URI, as the client sent it, without the query.
* `reason`: a code from a closed list, never free text:
  * `login`: `invalid-credentials`, `missing-credentials`, `malformed-credentials`, `store-failure`, `cross-site`;
  * `access`: `excluded`, `role`, `unauthenticated`, `policy`, `insecure-transport`;
  * `token`: `malformed`, `algorithm`, `signature`, `encryption`, `key`, `expired`, `not-yet-valid`, `issuer`,
    `audience`, `claims`, `invalid` (any other);
  * `devconsole.action`: `foreign-origin`, `missing-credential`, `wrong-credential`, `actions-off`.

**Escaping (log injection).** A value that is printable ASCII without a space, `"`, `\` or `=` is written as is.
Any other is quoted: `"` and `\` after a backslash, and every control character (CR and LF included), format
character (the bidirectional overrides), line or paragraph separator and lone surrogate as `\uXXXX`. A value is cut at
256 characters, ending with `...`. A line therefore never holds a line break, and a client cannot write a field of its
own (`user=alice outcome=success`): its `=` and spaces are inside quotes.

### Never logged

Passwords, failed or not; tokens, session ids, the console's token or secret, sent or expected; cookies; request and
response bodies; claims of a refused token; the message of a validator or an identity store (it may quote what the
client sent: Cervantes maps it to a reason code from the text before its first `(` or `:`). A user name is logged; a
failed password never is.

### Levels

`INFO` for a success (`login`, `logout`, `token`), `WARNING` for a failure or a denial. An application that wants
only the failures sets the logger to `WARNING`.

### Off is the application's choice

There is no Vidocq key. The logger is on wherever `INFO` is, which is the default; it is turned off, or down to
`WARNING`, or sent to its own file, in the logging configuration:

```properties
io.vidocq.security.audit.level=OFF
```

A Vidocq key would duplicate what every logging backend already does, and would need each brick to read
configuration, which a brick used outside Vidocq cannot.

### One small writer per brick, no shared module

A brick depends on the APIs it implements, not on `vidocq-runtime-spi` nor on another brick (workspace `AGENTS.md`),
and the four writers live in modules that share no Vidocq dependency: `foy-core` (Servlet), `kerckhoffs-core`
(Security), `cervantes-jaxrs` (REST) and the dev console extension (Chappe). A shared module would be a new artifact
every brick depends on, published and versioned for about forty lines. Each brick has its own package-private
`SecurityAudit` class instead, with the same logger name, the same seven fields and the same escaping, each tested
by its own unit tests against the format above. This ADR is the contract they follow; a change to the format changes
the four together.

## Consequences

* **+** An operator can answer "who logged in, from where, and what was refused" from one logger, routed where he
  wants, with no new dependency.
* **+** The format can be parsed by any log pipeline (`key=value`, logfmt-like) and cannot be forged by a client.
* **−** A refused or expired token, a wrong password: a client decides how many `WARNING` lines it writes. That is the
  purpose of an audit log, but its volume is the client's. An application behind no rate limit should route the
  logger to its own file with a size limit, or keep it at `WARNING` and rotate.
* **−** BASIC, CLIENT-CERT and bearer tokens write one `INFO` line per request. An application that serves many such
  requests sets the logger to `WARNING`.
* **−** Four copies of a small formatter. They are kept identical in behaviour by this ADR and their tests.

## Considered options

* **Nothing; leave it to the application.** An application cannot see a failed FORM or BASIC login, nor a token the
  filter refused: they never reach its code.
* **CDI events** (`@Observes LoginFailed`). Richer, but a brick used without CDI (Foy alone) could not fire them, and
  the operator still needs a log; an event API can come later on top of the same points.
* **A Vidocq key to turn it on.** Off by default would leave RC1 without a record unless the operator knew; on by
  default with a key to turn it off duplicates the logging configuration.
* **JSON lines.** Easier to parse, but not what the rest of the log is, and a JSON writer in each brick; `key=value`
  reads in a terminal and parses as well.

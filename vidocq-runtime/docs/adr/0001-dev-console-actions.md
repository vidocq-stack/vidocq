# ADR 0001 — Actions in the dev console

* Status: Accepted
* Date: 2026-09-23
* Deciders: Yann Blazart
* Issue: Vidocq/vidocq#118

## Context

The dev console is read-only by design. Its Security section says so: `GET` and `HEAD` only, "no endpoint that
changes anything". That choice kept its attack surface small while it was being built: a page on the loopback that
shows what the application is made of, and nothing a hostile page could make it do.

Quarkus's Dev UI shows what developers expect from such a page, and much of it changes something: set a log level,
rerun or clean the migrations, clear a cache, trigger a scheduled job, rerun the tests. Three of our own issues need it:
the logs panel (#119, a runtime log level), the migration panel (#120, migrate and clean-and-migrate), and
continuous testing (#122, rerun the tests).

The console already defends its reads:

* it listens on `127.0.0.1` by default, and warns (`VIDOCQ-DEVC-002`) on any other address;
* `HostGuard` answers only a request whose `Host` names the console, which stops DNS rebinding;
* no CORS header, so another site's page can send a request but never read the answer;
* `Content-Security-Policy: default-src 'self'; frame-ancestors 'none'`, `nosniff`, `no-referrer`;
* it is on in a `dev` launch only, and warns (`VIDOCQ-DEVC-001`) when forced on elsewhere.

A write is a different threat. An attacker does not need to read the answer to a `POST`: a page of any site the
developer visits can send one to `http://127.0.0.1:8888/…` (a "simple" cross-origin request, form-encoded, needs no
preflight). `HostGuard` does not stop it, since the browser sends `Host: 127.0.0.1:8888`. So an action needs a
check a cross-site request cannot pass.

## Decision

### SPI

A panel declares its actions with `DevConsolePanel.actions()`, a list of `PanelAction`:

```java
public record PanelAction(String id, String label, String confirmation, List<Argument> arguments,
                          Function<Map<String, String>, String> run) {

    public record Argument(String name, String label, List<String> allowedValues, String pattern) {}
}
```

* `id` follows the key rule; `label` is the button; `confirmation`, when not `null`, is the question the page asks
  before sending ("Drop every table of @Default and migrate again?"); `run` does the work and returns one short line
  of text for the page and the log.
* An action receives only the string arguments its panel declared (e.g. a logger name and a level for #119). Each
  `Argument` says what it accepts, a list of values (`Argument.oneOf`) or a regular expression the value matches as
  a whole (`Argument.matching`), 200 characters at most, and the console checks it before calling `run`: the panel
  declares, the console refuses. It never receives a class name, a path or a URL to act on.
* Actions exist in a `dev` launch only: in any other mode `actions()` is not even called, the snapshot carries
  neither the token nor an action, and the endpoint is absent: a `POST` there gets `405`, as a `POST` anywhere on
  a read-only console.

### Transport

`POST /api/action/{panel}/{action}` on the console's own listener, never the application's. A request is run only
when every check passes, in this order, each failure answering without running anything:

1. `HostGuard`, as today (`403`).
2. The method is `POST` (`405`), and the body is `application/json` (`415`). A cross-site form cannot send
   `application/json` without a CORS preflight, which the console never answers.
3. `Origin` is present and equals the console's own origin (`403`). Browsers send it on every `POST`. The console's
   own origin is `http://` followed by the `Host` the request was let in with by check 1: the origin of the page the
   console served there. So `localhost`, `127.0.0.1` and `[::1]` each work for the page opened under that name, but
   an `Origin` never passes with another name, scheme or port than its request's `Host`, and `null` never passes.
4. The header `X-Vidocq-Console-Token` equals a random token drawn once per boot from `SecureRandom` (32 bytes,
   hex), which the page reads from `GET /api/snapshot` (`403`). A cross-site page can send the header only through a
   preflight, and cannot read the snapshot to learn the token anyway.
5. The panel and the action exist (`404`), the body is at most 4 KiB (`413`), and it is one JSON object of strings
   whose keys are exactly the declared arguments, each value accepted (`400`).

Checks 2, 3 and 4 each suffice against a cross-site request; they are kept together because each is cheap and each
covers a different browser bug or proxy.

### Running

* An action runs on a virtual thread of the console, one at a time per panel; a second request while one runs
  answers `409`. The request waits for it: `200 {"result": "..."}`, or `500 {"error": "<exception class>"}`. The
  snapshot lists each action with whether it is running and its last outcome of the boot, so the page shows it
  after a reload too.
* Every run is logged at INFO: `Vidocq dev console: action migration/migrate by 127.0.0.1: <result>`,
  and shown in the page. A failure is logged at WARNING with its exception class, and the page shows the class, never
  the message, as for a failed sample.
* An action has a time limit (60 s by default); past it the request answers `202 {"state": "running"}`, the page
  says so, and the action keeps running; its outcome shows in the snapshot when it ends.

### Documentation

The Security section of `dev-console.adoc` replaces "Read-only" with the rules above. A new code,
`VIDOCQ-DEVC-006`, names an action request refused by checks 3 or 4: a cross-site attempt, logged at WARNING with
the origin it came from, once per origin, reason and boot (64 at most, since a client that is no browser can vary
its origin).

## Consequences

* **+** The console can do what the Dev UI does, behind a check a hostile page cannot pass, in `dev` only.
* **+** The rules live in one place, the console's handler. A panel declares what it offers and does the work, and
  never parses a request.
* **−** The console is no longer read-only: an action is code that changes the running application. A panel author
  must keep an action harmless outside development, which the `dev`-only rule enforces, and must never take a path,
  a class or a URL from the request.
* **−** One more thing to test: every check has a test that sends the request a hostile page could send, and shows it
  refused.

## Considered options

* **Stay read-only, act through the IDE or the CLI.** It is the safest, and it leaves #119, #120 and #122 out.
* **A separate admin listener with its own credentials.** Heavier to set up, for no gain on the loopback of a
  developer machine; it adds a secret to manage.
* **Only a `SameSite` cookie as CSRF token.** Works in current browsers, but a header token read from the snapshot
  is one rule for every client of the page, and needs no cookie handling in the console. The Dev MCP of #121 runs
  no action, so it needs no token: its read-only tools keep the checks of a read (`Host`, `Origin` when present,
  `application/json`), and an action through MCP would first need this ADR amended.

## Amendment 1 (2026-09-26) — JSON arguments, structured results, groups

* Status: Accepted
* Design: `docs/superpowers/specs/2026-09-26-mcp-inspector-design.md`

The MCP inspector of the `mcp` panel calls the application's tools with arguments a JSON Schema describes, and shows
what came back and the JSON-RPC exchange. The actions gain what it needs, in a form any panel can use.

### SPI

* `PanelAction.Argument.json(name, label, schema)`: the value is a JSON document; `schema` is a JSON Schema, as the
  text of a JSON object of at most 32 KiB, or the constructor throws. One action has at most one `json` argument,
  beside any `oneOf` and `matching` ones. The value reaches the action as its JSON text, in the same map.
  `accepts(String)` stays the only check: for `json`, "parses as a JSON object".
* `PanelAction.ActionResult(summary, contentType, body, error, details)`: `summary` is the line, at most 200
  characters, `done` for `null`; `body`, `text/plain` or `application/json`, and `details`, JSON shown folded, are at
  most 256 KiB each, truncated with `… truncated at 256 KiB`; `error` flags an outcome that is an error of the
  action's target, which is not an exception.
* A new constructor takes `Function<Map<String, String>, ActionResult> call`, a `group` (at most 40 characters) and a
  `description` (at most 2,000). The record keeps one internal form: an old `run` is wrapped as
  `args -> ActionResult.of(run.apply(args))`, and `run()` still returns the line, so existing panels change nothing.
* The records gain components: `PanelAction` is now `(id, label, confirmation, arguments, call, group, description)`
  and `PanelAction.Argument` gains `schema`. `run()` and the old constructors stay, so code that builds actions or
  calls `run()` compiles and behaves as before; a record deconstruction pattern, or reflection over the record
  components, written against the old records must be updated. `equals` now compares the internal `call`: an old
  `run` is wrapped anew by each constructor call, so two actions built from the same `run` are no longer equal.

### Transport

Check 5 becomes: the panel and the action exist (`404`); the body is at most **64 KiB for an action with a `json`
argument, 4 KiB otherwise**, checked before it is read (`413`); it is one JSON object of strings whose keys are
exactly the declared arguments, each value accepted, a `json` value parsing as a JSON object (`400`). The console
never validates a value against its schema: the action's target does.

### Running

* The answer to a request that returned is `200 {"result": summary, "error": true, "contentType": …, "body": …,
  "details": …}`, each of the last four only when set: an action returning one line still answers
  `{"result": "..."}`, and a page that reads `result` only still works.
* The logged result line is `summary`.
* The snapshot gives each action its `group` and `description` when set, each `json` argument its `schema` as a JSON
  object, and a last outcome that is an error `"error": true`. A panel keeps up to 128 actions.

### Unchanged

Everything else holds: dev launch only, the per-boot token, the same-origin check, `POST` of `application/json`, one
action at a time per panel, the 60 s limit, and the logging of every run.

### Consequences

* **+** A panel can take structured input and show structured output, which a tool inspector, a query runner or a
  message sender needs, with the same guards as every action.
* **−** A larger body and larger answers: the limits are fixed, and the console checks the body's size before it
  reads it.

## Amendment 2 (2026-12-09) — an action sent from a row of a table

* Status: Accepted

The `config` panel edits a key's value in its own row instead of a form above the table. The page gains a
convention any panel can use: a sample table column headed `PanelSample.EDIT_COLUMN` (`"edit"`), whose cell names
an action and its arguments, the one edited in place, and an action that puts the row back
(`dev-console-panels.adoc`, "An edit column").

* **Where an action is sent from.** Until now the page sent an action from its form only, after the user submitted
  it. It now also sends one from a row: the row's tick sends the cell's action with the arguments the panel wrote in
  the cell and the value the user typed, and the row's reset button sends the action the cell names as `"$undo"`
  with the cell's arguments, at once, with no form.
* **Confirmation.** A row never sends an action that declares a `confirmation`: the page offers no button for it,
  and the action stays in its form, which asks first, as before. The page never uses a blocking dialog.
* **Label.** The label of an action reached from the rows also names the button of a reset, and the fold that holds
  the form of the action a row edits with.

Unchanged: the request is the same `POST` of `application/json` with the per-boot token, run only when every check
of the transport passes, and the panel still checks every argument, those the page took from its own table included.

## Amendment 3 (2026-12-14) — actions on a console open to the network

* Status: Accepted

Checks 2, 3 and 4 stop a page of another site; none stops a program that is no browser. It writes the `Host` and
the `Origin` it likes, and reads `GET /api/snapshot`, which needs no credential, to learn the token, as the page does.
On the loopback, such a program runs on the developer's machine, unless a reverse proxy or a port forwarder there
relays the network to the console (left to the developer, documented). When `vidocq.devconsole.host` is not
`localhost` nor a loopback address, `HostGuard` lets in any IP address, so that program can be any peer of the
network, and the actions it reaches include SQL that commits, JPQL and JDQL updates and deletes, CSV imports and
repository calls. The token, handed out by an unauthenticated read, is then no credential.

* **The loopback is unchanged.** Same checks, same token, no extra step: the snapshot says `"actionAccess": "token"`.
* **Open to the network, the snapshot carries no token**, and `console.actionAccess` says what an action needs:
  * `off`, when `vidocq.devconsole.secret` is not set: check 4 refuses every action request (`403`, logged as
    `VIDOCQ-DEVC-006`, reason `actions off on the network`), and the page says the actions are off.
  * `secret`, when it is set: check 4 is the header `X-Vidocq-Console-Secret`, equal to that key, in place of the
    token. The console compares the SHA-256 of both with `MessageDigest.isEqual`, so the time depends neither on
    where they differ nor on their lengths, and never logs the value; the configuration panel reads it `configured`.
    The page asks for it once, in a banner (never a blocking dialog), keeps it in memory only, and asks again after
    a `403`.
* **`VIDOCQ-DEVC-002` says it**, in a `dev` launch: whether the actions, committed SQL included, are off or open to
  whoever knows the secret, and the hint names an SSH tunnel to the loopback as the preferred way, or the secret.
* **The dev MCP is unchanged**: its tools only read what the snapshot already shows to whoever passes `HostGuard`,
  which is the read exposure `VIDOCQ-DEVC-002` warns about.

Considered: refusing actions on the network outright (simplest, but it leaves no way to use them on a shared
development host, and the SSH tunnel stays available anyway); a secret on every request, the snapshot included
(it would also close the reads, a larger change to what a non-loopback console is, left to a later decision); and
the separate admin listener the original options set aside, still heavier than one key. The secret is opt-in and
applies only where the token cannot be a credential, which keeps the loopback as it was.

Left open: the console speaks plain HTTP, so the secret crosses the network in clear, and there is no attempt limit
beyond the strength of the secret the developer chose.

## Amendment 4 (2026-12-19) — the token in the page's document, never in the snapshot

* Status: Accepted

On the loopback, check 4 still rested on a token that `GET /api/snapshot` handed to whoever passed `HostGuard`, with
no credential: one read of a data endpoint by any local client, another user of the machine included, was enough to
run every action, SQL that commits among them.

* **The snapshot carries no token**, on the loopback as anywhere; nor does any other data endpoint. It still says
  `"actionAccess": "token"`.
* **The page's HTML document carries it**: `/` and `/index.html` are served by the console itself, the template
  `index.html` with `<meta name="vidocq-console-token" content="…">` first in its `<head>`, on the loopback of a dev
  boot only. The page's script reads it once, from the DOM. No inline script: the policy stays `default-src 'self'`.
* **The document is protected**: `Cache-Control: no-store`, `X-Frame-Options: DENY`, and
  `Content-Security-Policy: default-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'`; no
  `ETag` nor `Last-Modified` to revalidate a copy with.
* **The document goes to a page load only**: after the `Host` check, a request whose `Sec-Fetch-Dest` is not
  `document` or whose `Sec-Fetch-Mode` is not `navigate`, when sent, gets `403`. A client that sends neither, an
  older browser or a program, is let in as before.
* **The token is drawn once per JVM**, kept in the console's memory across dev reloads: the page reads it only when
  it loads, and an open tab must keep working after a reload, as the port of `vidocq.devconsole.port=0` does.
* **`/mcp` and `GET /api/language/*` are unchanged**, as amendment 3 decided: they only read.

This raises the cost of getting the token; it is no authentication. A program on the machine downloads the document
as a browser does and reads the token in it. The perimeter on the loopback stays "whoever can reach the console on
the machine", which `dev-console.adoc` now says in so many words.

Considered: a token file readable by the developer only, or a launch URL with the token in its fragment, printed by
the plugin (a real per-user credential, but a new step at every start and a change to how the console is opened, left
to a later decision); a token on every request, the snapshot included (the same, and it closes the reads too).

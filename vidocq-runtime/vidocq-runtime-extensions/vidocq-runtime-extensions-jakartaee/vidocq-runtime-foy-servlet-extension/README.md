# vidocq-runtime-foy-servlet-extension

Vidocq Runtime extension for Jakarta Servlet 6.1: it deploys the application's servlets, filters,
listeners, `web.xml`, web fragments and `ServletContainerInitializer`s with
[Foy](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/foy) and mounts them on the shared Chappe web server, next to
the other extensions (REST, OpenAPI, static files). Foy activates the CDI request context for
every request and, through `foy-cdi-vauban` and `vauban-webcontexts`, the session context.

## Use

```xml
<dependency>
    <groupId>io.vidocq.runtime.extensions.jakartaee</groupId>
    <artifactId>vidocq-runtime-foy-servlet-extension</artifactId>
</dependency>
```

and, in `<annotationProcessorPaths>`, the companion bundle
`vidocq-runtime-foy-servlet-extension-codegen`, without `<type>`: it is a jar since 0.4.0. `vidocq extension add servlet-foy`
adds both.

## Configuration

| Key | Default | Meaning |
|---|---|---|
| `vidocq.servlet.context-path` | the `web.xml` `<default-context-path>`, else `/` | Context path and mount prefix |
| `vidocq.servlet.listener` | `default` | Chappe listener of the mount |
| `vidocq.servlet.session-timeout` | `1800` | Session timeout in seconds, when no descriptor sets one |
| `vidocq.servlet.response-character-encoding` | `UTF-8` | Default response encoding, when no descriptor sets one; `ISO-8859-1` restores the Servlet default |
| `vidocq.servlet.users.<name>.password`, `.roles` | none | Development users of Foy's in-memory identity store |
| `vidocq.servlet.confidential-port` | the port the HTTPS listener bound; none (403) without one | HTTPS port of `CONFIDENTIAL`/`INTEGRAL` constraints |
| `vidocq.servlet.rotate-session-id-on-login` | `true` | Change the session id on login |
| `vidocq.servlet.form-login-origin-check` | `true` | `j_security_check` refuses (`403`) a login posted from another site (`Sec-Fetch-Site: cross-site`, or a foreign `Origin`) |
| `vidocq.servlet.max-parameter-count` | `1000` | Request parameters, query string and body together; `-1`: no limit |
| `vidocq.servlet.max-form-body-size` | `2097152` | Bytes of a form body read into parameters; `-1`: no limit |
| `vidocq.servlet.max-chunked-request-body-size` | `10485760` | Bytes of a body without `Content-Length`; `-1`: no limit |
| `vidocq.servlet.max-multipart-parts` | `50` | Parts of one multipart body; `-1`: no limit |
| `vidocq.servlet.max-multipart-part-header-size` | `8192` | Bytes of the header section of one part |
| `vidocq.servlet.max-multipart-part-headers` | `16` | Header lines of one part, its `Content-Disposition` included; `-1`: no limit |
| `vidocq.servlet.max-active-sessions` | `10000` | Live HTTP sessions; at the limit the oldest session holding nothing, or never joined by its client, makes room, else the least recently used one without a login; `503` when every session is in use or logged in; `-1`: no limit |
| `vidocq.servlet.max-sessions-per-principal` | `10` | Live sessions that hold the login of one caller; one more login ends that caller's oldest idle one, so one account cannot fill `max-active-sessions`; `-1`: no limit |

Security constraints authenticate against the application's `IdentityStore` bean
(`io.vidocq.jakartaee.foy.spi.security`) when it has one, else against the configured users; both together
fail at startup.

`vidocq.http.mount.<name>.type=servlet` mounts the application declaratively instead.

Documentation: the *Servlet (Foy)* section of
[`docs/en/modules/ROOT/pages/modules/vidocq-runtime-extensions.adoc`](../../../docs/en/modules/ROOT/pages/modules/vidocq-runtime-extensions.adoc).

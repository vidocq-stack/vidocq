/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.foy.internal.security;

import io.vidocq.chappe.api.Body;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.HttpMethod;
import io.vidocq.chappe.api.HttpVersion;
import io.vidocq.chappe.api.Request;
import io.vidocq.chappe.api.Response;
import io.vidocq.foy.internal.boot.WebAppModel;
import io.vidocq.foy.internal.boot.WebAppModel.FilterDecl;
import io.vidocq.foy.internal.boot.WebAppModel.FilterMappingDecl;
import io.vidocq.foy.internal.boot.WebAppModel.ListenerDecl;
import io.vidocq.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static io.vidocq.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The asterisk-form request target {@code *} (RFC 9110 section 9.3.7, RFC 9112 section 3.2.4) names the server, not a
 * resource of the application: only {@code OPTIONS} may use it, and the container answers it. No servlet, filter,
 * request listener or security constraint of the application sees it (BUG-20261209-128).
 */
class AsteriskFormTargetTest {

    static final AtomicInteger SERVLET_CALLS = new AtomicInteger();
    static final AtomicInteger FILTER_CALLS = new AtomicInteger();
    static final AtomicInteger LISTENER_CALLS = new AtomicInteger();

    /** The application's {@code /} servlet: it answers every method, and counts its calls. */
    public static class Root extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            SERVLET_CALLS.incrementAndGet();
            resp.getWriter().write("APP");
        }
    }

    /** A filter on {@code /*} that refuses every request it sees, and counts them. */
    public static class Refusing implements Filter {
        @Override public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException {
            FILTER_CALLS.incrementAndGet();
            ((HttpServletResponse) response).sendError(403);
        }
    }

    /** Counts the requests the application's listeners see. */
    public static class Listening implements ServletRequestListener {
        @Override public void requestInitialized(ServletRequestEvent sre) { LISTENER_CALLS.incrementAndGet(); }
    }

    /** An application of context {@code contextPath} whose every path needs the {@code admin} role. */
    private static WebAppModel guarded(String contextPath) {
        return WebAppModel.builder(contextPath)
                .listener(new ListenerDecl(Listening.class, Listening::new))
                .servlet(new ServletDecl("root", Root.class, Root::new, List.of("/"), Map.of(), -1, false))
                .filter(new FilterDecl("refusing", Refusing.class, Refusing::new, Map.of(), false))
                .filterMapping(new FilterMappingDecl("refusing", "/*", null, Set.of(DispatcherType.REQUEST)))
                .securityConstraints(List.of(constraint(List.of("/*"), List.of(), List.of(), List.of("admin"), null)))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
    }

    @BeforeEach
    void reset() {
        SERVLET_CALLS.set(0);
        FILTER_CALLS.set(0);
        LISTENER_CALLS.set(0);
    }

    @ParameterizedTest(name = "context \"{0}\"")
    @ValueSource(strings = {"/", "/ctx"})
    void optionsAsteriskIsAnsweredByTheContainerWithoutAnyApplicationCode(String contextPath) throws Exception {
        try (var app = new SecureApp(guarded(contextPath))) {
            String prefix = "/".equals(contextPath) ? "" : contextPath;
            assertEquals(401, app.get(prefix + "/x").statusCode(), "the constraint guards every path");
            LISTENER_CALLS.set(0);

            Reply reply = send(app.port, "OPTIONS", "*");

            assertEquals(200, reply.status(), reply.raw());
            assertEquals("GET, HEAD, POST, PUT, DELETE, OPTIONS", reply.header("Allow"), reply.raw());
            assertEquals("", reply.body(), "no servlet wrote the answer");
            assertEquals(0, SERVLET_CALLS.get(), "the application's / servlet never runs for *");
            assertEquals(0, FILTER_CALLS.get(), "the GET of the constraint check reached no filter either");
            assertEquals(0, LISTENER_CALLS.get(), "no request listener sees *");
        }
    }

    @Test
    void anotherMethodWithTheAsteriskIsRefusedOverTheWire() throws Exception {
        try (var app = new SecureApp(guarded("/"))) {
            for (String method : List.of("GET", "POST", "PUT", "DELETE")) {
                assertEquals(400, send(app.port, method, "*").status(), method);
            }
            assertEquals(0, SERVLET_CALLS.get());
            assertEquals(0, FILTER_CALLS.get());
        }
    }

    /**
     * The handler itself refuses {@code *} for any method other than {@code OPTIONS}, whatever the transport in
     * front of it lets through.
     */
    @Test
    void theHandlerRefusesTheAsteriskForAnyOtherMethodBeforeAnyApplicationCode() throws Exception {
        try (var app = new SecureApp(guarded("/"))) {
            for (HttpMethod method : HttpMethod.values()) {
                if (method == HttpMethod.OPTIONS) continue;
                Response response = app.deployment.handler().handle(new AsteriskRequest(method));
                assertEquals(400, response.status().code(), method.name());
            }
            Response options = app.deployment.handler().handle(new AsteriskRequest(HttpMethod.OPTIONS));
            assertEquals(200, options.status().code());
            assertEquals("GET, HEAD, POST, PUT, DELETE, OPTIONS", options.headers().firstOrNull("Allow"));
            assertEquals(0, SERVLET_CALLS.get(), "the application's / servlet never runs for *");
            assertEquals(0, FILTER_CALLS.get());
            assertEquals(0, LISTENER_CALLS.get(), "no request listener sees *, nor an error page the refusal");
        }
    }

    /** A request whose target is {@code *}, as a transport that does not check the method would hand it over. */
    private record AsteriskRequest(HttpMethod method) implements Request {
        @Override public URI uri() { return URI.create("*"); }
        @Override public String path() { return "*"; }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public Headers headers() { return Headers.of("Host", "localhost"); }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
    }

    private record Reply(int status, String head, String body, String raw) {
        String header(String name) {
            for (String line : head.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).equalsIgnoreCase(name)) return line.substring(colon + 1).strip();
            }
            return null;
        }
    }

    /** Sends the request target verbatim: an HTTP client cannot send the asterisk-form. */
    private static Reply send(int port, String method, String target) throws IOException {
        try (Socket s = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write((method + " " + target + " HTTP/1.1\r\nHost: localhost:" + port
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            s.getInputStream().transferTo(buf);
            String raw = buf.toString(StandardCharsets.UTF_8);
            int sp = raw.indexOf(' ');
            int status = Integer.parseInt(raw.substring(sp + 1, sp + 4));
            int bodyAt = raw.indexOf("\r\n\r\n");
            return new Reply(status, bodyAt < 0 ? raw : raw.substring(0, bodyAt),
                    bodyAt < 0 ? "" : raw.substring(bodyAt + 4), raw);
        }
    }
}

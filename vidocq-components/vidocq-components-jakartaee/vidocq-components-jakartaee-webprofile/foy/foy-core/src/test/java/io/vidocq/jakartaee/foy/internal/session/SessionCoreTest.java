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
package io.vidocq.jakartaee.foy.internal.session;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.Deployment;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ListenerDecl;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.bridge.HttpServletRequestImpl;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.CookieConfigDef;
import io.vidocq.jakartaee.foy.spi.session.SessionStore;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** Session core (Servlet 6.1 chapter 7): id change, expiry, timeout, URL rewriting, cookie flags. */
class SessionCoreTest {

    /** Routes on the path info: {@code /s/<op>}. */
    public static class Ops extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String op = req.getPathInfo() == null ? "" : req.getPathInfo().substring(1);
            var out = resp.getWriter();
            switch (op) {
                case "create" -> {
                    HttpSession s = req.getSession(true);
                    s.setAttribute("a", "1");
                    out.write("ID=" + s.getId());
                }
                case "change" -> {
                    HttpSession s = req.getSession(false);
                    String old = s.getId();
                    long created = s.getCreationTime();
                    String fresh = req.changeSessionId();
                    out.write("OLD=" + old + "|NEW=" + fresh + "|ID=" + s.getId() + "|A=" + s.getAttribute("a")
                            + "|CT=" + (created == s.getCreationTime())
                            + "|SAME=" + s.equals(req.getSession(false))
                            + "|REL=" + resp.encodeURL("page"));
                }
                case "hold" -> hold(req, resp);
                case "nochange" -> {
                    try {
                        req.changeSessionId();
                        out.write("NO-ISE");
                    } catch (IllegalStateException _) {
                        out.write("ISE");
                    }
                }
                case "timeout" -> out.write("MAX=" + req.getSession(true).getMaxInactiveInterval());
                case "encode" -> {
                    HttpSession s = req.getSession(true);
                    int port = req.getServerPort();
                    out.write("ID=" + s.getId()
                            + "|REL=" + resp.encodeURL("page?x=1#f")
                            + "|OTHER=" + resp.encodeURL("http://other.example/x")
                            + "|REDIR=" + resp.encodeRedirectURL("/ctx/a")
                            + "|OUT=" + resp.encodeURL("/other/b")
                            + "|ABS=" + resp.encodeURL("http://localhost:" + port + "/ctx/z#q"));
                }
                case "elsewhere", "x:elsewhere", "x'-alert(1)-'", "a\">b é" -> {
                    HttpSession s = req.getSession(true);
                    out.write("ID=" + s.getId()
                            + "|SPACE=" + resp.encodeURL(" https://evil.example/")
                            + "|BACKSLASH=" + resp.encodeURL("\\\\evil.example/")
                            + "|TAB=" + resp.encodeURL("ht\ttps://evil.example/")
                            + "|UP=" + resp.encodeURL("../../other-app/x")
                            + "|DOTS=" + resp.encodeURL("/ctx/../other-app/x")
                            + "|ENCODED_DOTS=" + resp.encodeURL("/ctx/%2E%2e/other-app/x")
                            + "|ABS_DOTS=" + resp.encodeRedirectURL("http://localhost:" + req.getServerPort()
                                    + "/ctx/../other-app/x")
                            + "|ABOVE_ROOT=" + resp.encodeURL("/../../ctx/x")
                            + "|UNPARSABLE=" + resp.encodeURL("page{x}")
                            + "|SIBLING=" + resp.encodeURL("../t")
                            + "|QUERY=" + resp.encodeURL("page?f={\"a\":1}")
                            + "|FRAGMENT=" + resp.encodeURL("/ctx/x#{y}")
                            + "|ABS_QUERY=" + resp.encodeURL("http://localhost:" + req.getServerPort()
                                    + "/ctx/x?q={b}")
                            + "|QUERY_ONLY=" + resp.encodeURL("?a=b")
                            + "|QUERY_ONLY_FRAGMENT=" + resp.encodeURL("?a=b#f"));
                }
                case "peek" -> {
                    HttpSession s = req.getSession(false);
                    out.write("REQ=" + req.getRequestedSessionId() + "|S=" + (s == null ? null : s.getId()));
                }
                case "source" -> {
                    HttpSession s = req.getSession(false);
                    out.write("REQ=" + req.getRequestedSessionId() + "|S=" + (s == null ? null : s.getId())
                            + "|COOKIE=" + req.isRequestedSessionIdFromCookie()
                            + "|URL=" + req.isRequestedSessionIdFromURL());
                }
                case "last" -> {
                    HttpSession s = req.getSession(true);
                    out.write("LA=" + s.getLastAccessedTime() + "|CT=" + s.getCreationTime());
                }
                case "createchange" -> {
                    String created = req.getSession(true).getId();
                    out.write("CREATED=" + created + "|NEW=" + req.changeSessionId());
                }
                case "untouched" -> out.write("UNTOUCHED");
                default -> out.write("?");
            }
        }

        /**
         * Waits for {@link #release} after signalling {@link #held}, then does what {@code then}
         * names with the session: {@code get}, {@code create}, {@code encode} (writes
         * {@code encodeURL("page")}), {@code change} (writes the new id, or {@code ISE}), anything
         * else leaves it untouched. With {@code early=1} the
         * servlet takes the session before waiting.
         */
        private static void hold(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession early = "1".equals(req.getParameter("early")) ? req.getSession(false) : null;
            held.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            String then = String.valueOf(req.getParameter("then"));
            String result = switch (then) {
                case "get" -> idOf(req.getSession(false));
                case "create" -> idOf(req.getSession(true));
                case "encode" -> resp.encodeURL("page");
                case "change" -> {
                    try {
                        yield req.changeSessionId();
                    } catch (IllegalStateException _) {
                        yield "ISE";
                    }
                }
                default -> "UNTOUCHED";
            };
            resp.getWriter().write("EARLY=" + idOf(early) + "|" + then.toUpperCase(Locale.ROOT) + "=" + result);
        }

        private static String idOf(HttpSession s) {
            return s == null ? null : s.getId();
        }
    }

    /** The {@code hold} operation: signalled once it holds, waits for {@link #release}. */
    static volatile CountDownLatch held = new CountDownLatch(0);
    static volatile CountDownLatch release = new CountDownLatch(0);

    /** Records id changes and session destructions. */
    public static class Recorder implements HttpSessionIdListener, HttpSessionListener {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        @Override public void sessionIdChanged(HttpSessionEvent event, String oldSessionId) {
            events.add("changed:" + oldSessionId + "->" + event.getSession().getId());
        }
        @Override public void sessionDestroyed(HttpSessionEvent se) {
            events.add("destroyed:" + se.getSession().getId());
        }
    }

    record Reply(int status, String body, String head) {
        List<String> headers(String name) {
            var values = new ArrayList<String>();
            for (String line : head.split("\r\n", -1)) {
                int c = line.indexOf(':');
                if (c > 0 && line.substring(0, c).equalsIgnoreCase(name)) values.add(line.substring(c + 1).trim());
            }
            return values;
        }
        String value(String key) {
            for (String part : body.split("\\|", -1)) {
                if (part.startsWith(key + "=")) return part.substring(key.length() + 1);
            }
            return null;
        }
    }

    private Server server;
    private Deployment deployment;
    private int port;
    private SessionManager manager;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
        if (manager != null) manager.close();
    }

    private static ServletDecl ops() {
        return new ServletDecl("ops", Ops.class, Ops::new, List.of("/s/*"), Map.of(), -1, true);
    }

    /** The {@code COOKIE} and {@code URL} modes an application asks for with {@code <tracking-mode>}. */
    private static WebAppModel.Builder withUrlTracking(WebAppModel.Builder model) {
        return model.trackingModes(EnumSet.of(SessionTrackingMode.COOKIE, SessionTrackingMode.URL));
    }

    private void deploy(WebAppModel.Builder model) {
        deployment = WebAppDeployer.deploy(model.build(), DeployOptions.defaults(getClass().getClassLoader()));
        var r = TestServerLauncherAccess.start(deployment.handler());
        server = r.server();
        port = r.port();
    }

    private Reply get(String target, String cookie) throws IOException {
        try (Socket s = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            String cookieLine = cookie == null ? "" : "Cookie: " + cookie + "\r\n";
            out.write(("GET " + target + " HTTP/1.1\r\nHost: localhost:" + port + "\r\n" + cookieLine
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            s.getInputStream().transferTo(buf);
            String raw = buf.toString(StandardCharsets.UTF_8);
            int sp = raw.indexOf(' ');
            int status = Integer.parseInt(raw.substring(sp + 1, sp + 4));
            int bodyAt = raw.indexOf("\r\n\r\n");
            return new Reply(status, bodyAt < 0 ? "" : raw.substring(bodyAt + 4),
                    bodyAt < 0 ? raw : raw.substring(0, bodyAt));
        }
    }

    // ---- changeSessionId ----

    @Test
    void changeSessionIdKeepsAttributesAndFiresTheListener() throws Exception {
        var recorder = new Recorder();
        deploy(WebAppModel.builder("/ctx").servlet(ops())
                .listener(new ListenerDecl(Recorder.class, () -> recorder)));
        String id = get("/ctx/s/create", null).value("ID");

        var r = get("/ctx/s/change", "JSESSIONID=" + id);
        assertEquals(200, r.status(), r.body());
        String fresh = r.value("NEW");
        assertEquals(id, r.value("OLD"));
        assertNotEquals(id, fresh);
        assertEquals(fresh, r.value("ID"));
        assertEquals("1", r.value("A"));
        assertEquals("true", r.value("CT"));
        assertEquals("true", r.value("SAME"));
        assertEquals(List.of("changed:" + id + "->" + fresh), recorder.events);
        assertTrue(r.headers("Set-Cookie").stream().anyMatch(c -> c.startsWith("JSESSIONID=" + fresh)),
                r.head());

        // The new id resolves the same session; the old one is gone.
        assertEquals("1", get("/ctx/s/change", "JSESSIONID=" + fresh).value("A"));
        assertEquals("ISE", get("/ctx/s/nochange", "JSESSIONID=" + id).body());
    }

    @Test
    void changeSessionIdWithoutSessionThrows() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        assertEquals("ISE", get("/ctx/s/nochange", null).body());
    }

    // ---- an id change reaches only the request that made it (BUG-20261206-106) ----

    /** A reply to a request held on the session's old id, released once another request changed the id. */
    private record Rotated(Reply held, String oldId, String newId) {}

    /**
     * Opens a {@code hold} request with {@code query} on a new session, lets another request change
     * the session id once the first one is held, then releases it. {@code url} sends the id as a
     * {@code ;jsessionid=} path parameter, otherwise as a cookie.
     */
    private Rotated rotateWhileHeld(String query, boolean url) throws Exception {
        String id = get("/ctx/s/create", null).value("ID");
        held = new CountDownLatch(1);
        release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var reply = executor.submit(() -> url
                    ? get("/ctx/s/hold;jsessionid=" + id + "?" + query, null)
                    : get("/ctx/s/hold?" + query, "JSESSIONID=" + id));
            try {
                assertTrue(held.await(10, TimeUnit.SECONDS), "the held request reached the servlet");
                var change = url ? get("/ctx/s/change;jsessionid=" + id, null)
                        : get("/ctx/s/change", "JSESSIONID=" + id);
                String fresh = change.value("NEW");
                assertNotEquals(id, fresh, change.body());
                assertTrue(change.headers("Set-Cookie").stream()
                                .anyMatch(c -> c.startsWith("JSESSIONID=" + fresh + ";")),
                        "the request that changed the id sends it: " + change.head());
                if (url) assertEquals("page;jsessionid=" + fresh, change.value("REL"), "and rewrites its URLs with it");
                release.countDown();
                return new Rotated(reply.get(10, TimeUnit.SECONDS), id, fresh);
            } finally {
                release.countDown();
            }
        }
    }

    /** The request in flight on the old id is not sent the new id, which only the login request may hand out. */
    @Test
    void aRequestInFlightOnTheOldIdIsNotSentTheNewId() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var r = rotateWhileHeld("then=none", false);
        assertEquals("EARLY=null|NONE=UNTOUCHED", r.held().body());
        assertEquals(List.of(), r.held().headers("Set-Cookie"), r.held().head());
    }

    /**
     * The old id is no longer valid: a request on it that had not used the session yet does not
     * reach it after the change, and a session it creates is a new one, sent under its own id.
     */
    @Test
    void aRequestInFlightOnTheOldIdNoLongerReachesTheSession() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var get = rotateWhileHeld("then=get", false);
        assertEquals("EARLY=null|GET=null", get.held().body());
        assertEquals(List.of(), get.held().headers("Set-Cookie"), get.held().head());

        var create = rotateWhileHeld("then=create", false);
        String created = create.held().value("CREATE");
        assertNotEquals(create.oldId(), created);
        assertNotEquals(create.newId(), created);
        assertEquals(List.of(created), create.held().headers("Set-Cookie").stream()
                .map(c -> c.substring("JSESSIONID=".length(), c.indexOf(';'))).toList(), create.held().head());
    }

    /** A request that already held the session keeps it (as Tomcat), but is still not sent the new id. */
    @Test
    void aRequestThatAlreadyHeldTheSessionKeepsItWithoutBeingSentTheNewId() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var r = rotateWhileHeld("early=1&then=get", false);
        assertEquals("EARLY=" + r.newId() + "|GET=" + r.newId(), r.held().body());
        assertEquals(List.of(), r.held().headers("Set-Cookie"), r.held().head());
    }

    /** With URL tracking, the request in flight on the old id does not rewrite its URLs with the new id. */
    @Test
    void aRequestInFlightOnTheOldIdDoesNotEncodeTheNewIdInUrls() throws Exception {
        deploy(withUrlTracking(WebAppModel.builder("/ctx").servlet(ops())));
        var untouched = rotateWhileHeld("then=encode", true);
        assertEquals("EARLY=null|ENCODE=page", untouched.held().body());
        assertEquals(List.of(), untouched.held().headers("Set-Cookie"), untouched.held().head());

        var early = rotateWhileHeld("early=1&then=encode", true);
        assertEquals("EARLY=" + early.newId() + "|ENCODE=page", early.held().body());
        assertEquals(List.of(), early.held().headers("Set-Cookie"), early.held().head());
    }

    /**
     * A request that held the session on the old id cannot change the id again once another
     * request changed it: it would get the session (with its attributes) under an id of its own,
     * and the other request's client would lose it.
     */
    @Test
    void aRequestThatHeldTheSessionCannotChangeAnIdAnotherRequestChanged() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var r = rotateWhileHeld("early=1&then=change", false);
        assertEquals("EARLY=" + r.newId() + "|CHANGE=ISE", r.held().body());
        assertEquals(List.of(), r.held().headers("Set-Cookie"), r.held().head());
        assertEquals("REQ=" + r.newId() + "|S=" + r.newId(), get("/ctx/s/peek", "JSESSIONID=" + r.newId()).body(),
                "the other request's id still names the session");
    }

    /** The request that created a session may change its id, and sends the last one. */
    @Test
    void theRequestThatCreatedTheSessionMayChangeItsId() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var r = get("/ctx/s/createchange", null);
        String fresh = r.value("NEW");
        assertNotEquals(r.value("CREATED"), fresh);
        assertEquals(1, r.headers("Set-Cookie").size(), r.head());
        assertTrue(r.headers("Set-Cookie").getFirst().startsWith("JSESSIONID=" + fresh + ";"), r.head());
    }

    /** A store whose look-up of {@code armed} pauses after it found the session, until {@code resume}. */
    private static final class PausingStore implements SessionStore {
        private final InMemorySessionStore delegate = new InMemorySessionStore();
        final CountDownLatch found = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        volatile String armed;

        @Override public Optional<HttpSession> get(String id) {
            var result = delegate.get(id);
            if (id.equals(armed)) {
                armed = null;
                found.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never resumed");
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return result;
        }
        @Override public void put(HttpSession session) { delegate.put(session); }
        @Override public void remove(String id) { delegate.remove(id); }
        @Override public int size() { return delegate.size(); }
        @Override public void rename(String oldId, HttpSession session) { delegate.rename(oldId, session); }
    }

    /**
     * Another request changes the id between the look-up of the requested session and its
     * return: the request on the old id does not get it.
     */
    @Test
    void anIdChangedDuringTheLookUpIsNotHandedOut() throws Exception {
        var store = new PausingStore();
        var ctx = new VidocqServletContext("/");
        ctx.setSessionTrackingModes(EnumSet.of(SessionTrackingMode.URL));
        manager = new SessionManager(store, ctx, 1800);
        HttpSessionImpl session = manager.createNew();
        String old = session.getId();
        var req = new HttpServletRequestImpl(new FakeRequest("/x", false), ctx, "", "/x",
                null, manager);
        req.setUrlSessionId(old);
        store.armed = old;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var got = executor.submit(() -> req.getSession(false));
            try {
                assertTrue(store.found.await(10, TimeUnit.SECONDS), "the look-up found the session");
                String fresh = manager.changeSessionId(session);
                store.resume.countDown();
                assertNull(got.get(10, TimeUnit.SECONDS), "the session now under " + fresh + " is not handed out");
                assertNull(req.getSession(false));
                assertNull(req.sessionIdToSend());
            } finally {
                store.resume.countDown();
            }
        }
        req.endSessionAccess();
    }

    // ---- last accessed time ----

    @Test
    void lastAccessedTimeIsThePreviousRequestTime() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var first = get("/ctx/s/last", null);
        String cookie = first.headers("Set-Cookie").getFirst().split(";", -1)[0];
        assertEquals(first.value("CT"), first.value("LA"), "a new session was last accessed at creation");
        long afterFirst = System.currentTimeMillis();
        SessionWaits.clockAdvances(30);
        long beforeSecond = System.currentTimeMillis();
        var second = get("/ctx/s/last", cookie);
        long la = Long.parseLong(second.value("LA"));
        assertTrue(la <= afterFirst, "last accessed " + la + " must be the previous request, before " + afterFirst);
        assertTrue(la < beforeSecond);
        SessionWaits.clockAdvances(30);
        var third = get("/ctx/s/last", cookie);
        assertTrue(Long.parseLong(third.value("LA")) >= beforeSecond, "the second request is now the last access");
    }

    /**
     * Section 7.6: a session is accessed when a request that is part of it is handled, whether or
     * not the application calls {@code getSession} (the TCK's expireHttpSessionTest fetches a static
     * page between two session requests and expects that page to be the last access).
     */
    @Test
    void aRequestCarryingTheSessionIdAccessesTheSessionWithoutGetSession() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var first = get("/ctx/s/last", null);
        String cookie = first.headers("Set-Cookie").getFirst().split(";", -1)[0];
        SessionWaits.clockAdvances(30);
        long before = System.currentTimeMillis();
        assertEquals("UNTOUCHED", get("/ctx/s/untouched", cookie).body());
        long after = System.currentTimeMillis();
        SessionWaits.clockAdvances(30);
        long la = Long.parseLong(get("/ctx/s/last", cookie).value("LA"));
        assertTrue(la >= before && la <= after,
                "last accessed " + la + " must be the request that did not call getSession, in [" + before
                        + ", " + after + "]");
    }

    @Test
    void anUnknownSessionIdOnARequestNotCallingGetSessionCreatesNoSession() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        int before = sessionCount();
        var r = get("/ctx/s/untouched", "JSESSIONID=0123456789abcdef0123456789abcdef");
        assertEquals("UNTOUCHED", r.body());
        assertEquals(List.of(), r.headers("Set-Cookie"), r.head());
        assertEquals(before, sessionCount(), "no session created");
    }

    private int sessionCount() {
        return deployment.sessionManager().store().sessions().size();
    }

    // ---- expiry ----

    /** Records destruction with the attribute still readable, and the unbinding. */
    static final class Probe implements HttpSessionListener, HttpSessionBindingListener {
        final CountDownLatch destroyed = new CountDownLatch(1);
        final CountDownLatch unbound = new CountDownLatch(1);
        volatile Object attributeSeenOnDestroy;
        @Override public void sessionDestroyed(HttpSessionEvent se) {
            attributeSeenOnDestroy = se.getSession().getAttribute("probe");
            destroyed.countDown();
        }
        @Override public void valueUnbound(HttpSessionBindingEvent event) { unbound.countDown(); }
    }

    private SessionManager shortLived(Probe probe, InMemorySessionStore store) {
        var registry = new ListenerRegistry();
        registry.register(probe);
        manager = new SessionManager(store, new VidocqServletContext("/"), 1);
        manager.setListenerRegistry(registry);
        return manager;
    }

    @Test
    void reaperFiresSessionDestroyed() throws Exception {
        var probe = new Probe();
        var store = new InMemorySessionStore();
        var m = shortLived(probe, store);
        var s = m.createNew();
        s.setAttribute("probe", probe);
        m.startReaper(Duration.ofMillis(100));
        assertTrue(m.isReaperRunning());
        assertTrue(probe.destroyed.await(5, TimeUnit.SECONDS), "sessionDestroyed not fired by the reaper");
        assertTrue(probe.unbound.await(5, TimeUnit.SECONDS), "valueUnbound not fired by the reaper");
        assertSame(probe, probe.attributeSeenOnDestroy, "attributes are readable in sessionDestroyed");
        assertTrue(s.isInvalidated());
        // The reaper removes the session after it unbinds the attributes.
        SessionWaits.isEmpty(store);
    }

    @Test
    void reaperFiresListenersWithTheApplicationClassLoader() throws Exception {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        var appLoader = new ClassLoader(original) {};
        var otherLoader = new ClassLoader(original) {};
        var seen = new java.util.concurrent.atomic.AtomicReference<ClassLoader>();
        var destroyed = new java.util.concurrent.CountDownLatch(1);
        var registry = new ListenerRegistry();
        registry.register(new jakarta.servlet.http.HttpSessionListener() {
            @Override public void sessionDestroyed(jakarta.servlet.http.HttpSessionEvent se) {
                seen.set(Thread.currentThread().getContextClassLoader());
                destroyed.countDown();
            }
        });
        // Deployment: the context knows the application's class loader (DeployOptions, BUG-20261022-06).
        var context = new VidocqServletContext("/");
        context.setApplicationClassLoader(appLoader);
        SessionManager m = new SessionManager(new InMemorySessionStore(), context, 1);
        manager = m;
        m.setListenerRegistry(registry);
        m.createNew();
        runUnder(otherLoader, () -> m.startReaper(Duration.ofMillis(100)));
        assertTrue(destroyed.await(5, TimeUnit.SECONDS), "sessionDestroyed not fired by the reaper");
        assertSame(appLoader, seen.get());
    }

    /** Runs {@code action} with {@code loader} as the context class loader, then restores the previous one. */
    private static <T> T under(ClassLoader loader, Supplier<T> action) {
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        current.setContextClassLoader(loader);
        try {
            return action.get();
        } finally {
            current.setContextClassLoader(previous);
        }
    }

    /** Runs {@code action} with {@code loader} as the context class loader, then restores the previous one. */
    private static void runUnder(ClassLoader loader, Runnable action) {
        under(loader, () -> {
            action.run();
            return null;
        });
    }

    @Test
    void lazyExpiryFiresSessionDestroyed() {
        var probe = new Probe();
        var store = new InMemorySessionStore();
        var m = shortLived(probe, store);
        var s = m.createNew();
        s.setAttribute("probe", probe);
        SessionWaits.clockAdvances(1_200);
        assertNull(m.find(s.getId()));
        assertEquals(0, probe.destroyed.getCount());
        assertEquals(0, probe.unbound.getCount());
        assertEquals(0, store.size());
    }

    @Test
    void aSessionInUseIsNotExpired() {
        var probe = new Probe();
        var m = shortLived(probe, new InMemorySessionStore());
        var s = m.createNew();
        s.beginAccess();
        SessionWaits.clockAdvances(1_200);
        m.reap();
        assertFalse(s.isInvalidated(), "an in-flight request keeps its session alive");
        s.endAccess();
        SessionWaits.clockAdvances(1_200);
        m.reap();
        assertTrue(s.isInvalidated());
        assertEquals(0, probe.destroyed.getCount());
    }

    @Test
    void reaperPeriodFollowsTheTimeout() {
        assertEquals(Duration.ofSeconds(60), SessionManager.reaperPeriodFor(1800));
        assertEquals(Duration.ofSeconds(5), SessionManager.reaperPeriodFor(10));
        assertEquals(Duration.ofSeconds(1), SessionManager.reaperPeriodFor(1));
        assertEquals(Duration.ofSeconds(60), SessionManager.reaperPeriodFor(0));
    }

    @Test
    void undeployStopsTheReaper() throws Exception {
        var recorder = new Recorder();
        deploy(WebAppModel.builder("/ctx").servlet(ops())
                .listener(new ListenerDecl(Recorder.class, () -> recorder)));
        String id = get("/ctx/s/create", null).value("ID");
        SessionManager sessions = deployment.sessionManager();
        assertTrue(sessions.isReaperRunning());
        deployment.close();
        deployment = null;
        server.stop();
        server = null;
        assertFalse(sessions.isReaperRunning());
        assertEquals(List.of("destroyed:" + id), recorder.events, "live sessions are invalidated on undeploy");
    }

    // ---- session timeout ----

    @Test
    void sciSetSessionTimeoutIsHonoured() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops())
                .initializer((classes, ctx) -> ctx.setSessionTimeout(7)));
        assertEquals("MAX=420", get("/ctx/s/timeout", null).body());
    }

    public static class TimeoutListener implements ServletContextListener {
        @Override public void contextInitialized(ServletContextEvent sce) {
            sce.getServletContext().setSessionTimeout(3);
        }
    }

    @Test
    void listenerSetSessionTimeoutIsHonoured() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).sessionTimeoutMinutes(10)
                .listener(new ListenerDecl(TimeoutListener.class, TimeoutListener::new)));
        assertEquals("MAX=180", get("/ctx/s/timeout", null).body());
    }

    // ---- tracking modes and URL rewriting ----

    @Test
    void encodeUrlAddsJsessionidWhenUrlTrackingIsOn() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops())
                .trackingModes(EnumSet.of(SessionTrackingMode.COOKIE, SessionTrackingMode.URL)));
        var r = get("/ctx/s/encode", null);
        String id = r.value("ID");
        assertEquals("page;jsessionid=" + id + "?x=1#f", r.value("REL"));
        assertEquals("http://other.example/x", r.value("OTHER"));
        assertEquals("/ctx/a;jsessionid=" + id, r.value("REDIR"));
        assertEquals("/other/b", r.value("OUT"));
        assertEquals("http://localhost:" + port + "/ctx/z;jsessionid=" + id + "#q", r.value("ABS"));

        // Session known through the cookie: no rewriting.
        var viaCookie = get("/ctx/s/encode", "JSESSIONID=" + id);
        assertEquals(id, viaCookie.value("ID"));
        assertEquals("page?x=1#f", viaCookie.value("REL"));

        // Session known through the URL: rewriting continues.
        var viaUrl = get("/ctx/s/encode;jsessionid=" + id, null);
        assertEquals(id, viaUrl.value("ID"));
        assertEquals("page;jsessionid=" + id + "?x=1#f", viaUrl.value("REL"));
    }

    /** BUG-20261210-13: a URL a browser resolves outside the application never carries the session id. */
    @Test
    void encodeUrlLeavesAUrlThatResolvesOutsideTheApplicationUnchanged() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));
        var r = get("/ctx/s/elsewhere", null);
        String id = r.value("ID");
        assertEquals(" https://evil.example/", r.value("SPACE"));
        assertEquals("\\\\evil.example/", r.value("BACKSLASH"));
        assertEquals("ht\ttps://evil.example/", r.value("TAB"));
        assertEquals("../../other-app/x", r.value("UP"));
        assertEquals("/ctx/../other-app/x", r.value("DOTS"));
        assertEquals("/ctx/%2E%2e/other-app/x", r.value("ENCODED_DOTS"));
        assertEquals("http://localhost:" + port + "/ctx/../other-app/x", r.value("ABS_DOTS"));
        assertEquals("/../../ctx/x", r.value("ABOVE_ROOT"));
        assertEquals("page{x}", r.value("UNPARSABLE"));
        assertEquals("../t;jsessionid=" + id, r.value("SIBLING"));
        // The query and the fragment do not change where the URL leads: characters URI refuses there are kept.
        assertEquals("page;jsessionid=" + id + "?f={\"a\":1}", r.value("QUERY"));
        assertEquals("/ctx/x;jsessionid=" + id + "#{y}", r.value("FRAGMENT"));
        assertEquals("http://localhost:" + port + "/ctx/x;jsessionid=" + id + "?q={b}", r.value("ABS_QUERY"));
    }

    /**
     * BUG-20261210-54: a URL made of a query alone leads to the request's own path. The session id goes after that
     * path's last segment, which the URL then names: {@code ;jsessionid=X?a=b} alone would lead a browser to the
     * parent directory ({@code /ctx/s/;jsessionid=X}).
     */
    @Test
    void encodeUrlOfAQueryAloneKeepsTheRequestsPath() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));
        var first = get("/ctx/s/elsewhere", null);
        String id = first.value("ID");
        assertEquals("elsewhere;jsessionid=" + id + "?a=b", first.value("QUERY_ONLY"));
        assertEquals("elsewhere;jsessionid=" + id + "?a=b#f", first.value("QUERY_ONLY_FRAGMENT"));

        // The client follows such a URL: the id it sends in the path is not repeated.
        var followed = get("/ctx/s/elsewhere;jsessionid=" + id + "?a=b", null);
        assertEquals(id, followed.value("ID"));
        assertEquals("elsewhere;jsessionid=" + id + "?a=b", followed.value("QUERY_ONLY"));
    }

    /** A last segment holding a colon is written percent-encoded, so a browser does not read its start as a scheme. */
    @Test
    void encodeUrlOfAQueryAloneUnderASegmentWithAColonKeepsItRelative() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));
        var r = get("/ctx/s/x:elsewhere", null);
        assertEquals("x%3Aelsewhere;jsessionid=" + r.value("ID") + "?a=b", r.value("QUERY_ONLY"));
    }

    /**
     * The last segment the client chose is decoded and written again with every character outside the RFC 3986
     * unreserved set percent-encoded: a quote, a parenthesis or a decoded character cannot end a string of the page
     * the URL is written into.
     */
    @Test
    void encodeUrlOfAQueryAloneWritesTheRequestsLastSegmentEncoded() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));

        var quote = get("/ctx/s/x'-alert(1)-'", null);
        assertEquals("x%27-alert%281%29-%27;jsessionid=" + quote.value("ID") + "?a=b", quote.value("QUERY_ONLY"), quote::toString);

        var escaped = get("/ctx/s/a%22%3Eb%20%C3%A9", null);
        assertEquals("a%22%3Eb%20%C3%A9;jsessionid=" + escaped.value("ID") + "?a=b", escaped.value("QUERY_ONLY"));
    }

    @Test
    void encodeUrlIsIdentityWithoutUrlTracking() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.COOKIE)));
        var r = get("/ctx/s/encode", null);
        assertEquals("page?x=1#f", r.value("REL"));
        assertEquals("/ctx/a", r.value("REDIR"));
    }

    @Test
    void urlOnlyTrackingEmitsNoSessionCookie() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));
        var r = get("/ctx/s/encode", null);
        assertNotNull(r.value("ID"));
        assertEquals(List.of(), r.headers("Set-Cookie"));
    }

    // ---- Secure cookie ----

    /** A request as Chappe would hand it, on a TLS connection or not. */
    record FakeRequest(String path, boolean isSecure) implements Request {
        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create(scheme() + "://localhost" + path); }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public Headers headers() { return Headers.of("Host", "localhost"); }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
        @Override public String scheme() { return isSecure ? "https" : "http"; }
    }

    private List<String> setCookies(boolean secure) throws Exception {
        return deployment.handler().handle(new FakeRequest("/ctx/s/create", secure)).headers().all("Set-Cookie");
    }

    @Test
    void secureRequestGetsSecureCookie() throws Exception {
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/ctx").servlet(ops()).build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var secure = setCookies(true);
        assertEquals(1, secure.size(), secure.toString());
        assertTrue(secure.getFirst().contains("; Secure"), secure.getFirst());
        var plain = setCookies(false);
        assertEquals(1, plain.size(), plain.toString());
        assertFalse(plain.getFirst().contains("Secure"), plain.getFirst());
    }

    @Test
    void explicitlyInsecureCookieConfigWinsOnSecureRequests() throws Exception {
        var config = new CookieConfigDef(null, null, null, null, null, Boolean.FALSE, null, Map.of());
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/ctx").servlet(ops()).cookieConfig(config).build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var secure = setCookies(true);
        assertEquals(1, secure.size(), secure.toString());
        assertFalse(secure.getFirst().contains("Secure"), secure.getFirst());
    }

    @Test
    void explicitlySecureCookieConfigAppliesToPlainRequests() throws Exception {
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/ctx").servlet(ops())
                        .initializer((classes, ctx) -> ctx.getSessionCookieConfig().setSecure(true)).build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var plain = setCookies(false);
        assertTrue(plain.getFirst().contains("; Secure"), plain.getFirst());
    }

    // ---- fix round 1 ----

    @Test
    void defaultTrackingModeIsCookieAlone() {
        var ctx = new VidocqServletContext("/");
        assertEquals(EnumSet.of(SessionTrackingMode.COOKIE), ctx.getDefaultSessionTrackingModes());
        assertEquals(ctx.getDefaultSessionTrackingModes(), ctx.getEffectiveSessionTrackingModes());
    }

    /** By default the session id travels in no URL: {@code encodeURL} adds nothing, even before the cookie came back. */
    @Test
    void defaultModesNeverRewriteUrls() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        var r = get("/ctx/s/encode", null);
        assertEquals("page?x=1#f", r.value("REL"));
        assertEquals(1, r.headers("Set-Cookie").size(), r.head());
    }

    /** By default a {@code ;jsessionid=} path parameter does not find the session it names. */
    @Test
    void defaultModesIgnoreAUrlSessionId() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()));
        String id = get("/ctx/s/create", null).value("ID");
        assertEquals("REQ=null|S=null", get("/ctx/s/peek;jsessionid=" + id, null).body());
        assertEquals("REQ=" + id + "|S=" + id, get("/ctx/s/peek", "JSESSIONID=" + id).body());
    }

    /** {@code setSessionTrackingModes} still turns URL tracking on. */
    @Test
    void anInitializerCanTurnUrlTrackingOn() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).initializer((classes, ctx) -> ctx.setSessionTrackingModes(
                EnumSet.of(SessionTrackingMode.COOKIE, SessionTrackingMode.URL))));
        String id = get("/ctx/s/create", null).value("ID");
        assertEquals("REQ=" + id + "|S=" + id, get("/ctx/s/peek;jsessionid=" + id, null).body());
    }

    @Test
    void cookieAndUrlModesRewriteUrlsUntilTheClientSendsTheCookie() throws Exception {
        deploy(withUrlTracking(WebAppModel.builder("/ctx").servlet(ops())));
        var r = get("/ctx/s/encode", null);
        String id = r.value("ID");
        assertEquals("page;jsessionid=" + id + "?x=1#f", r.value("REL"));
        assertEquals(1, r.headers("Set-Cookie").size(), r.head());
        assertEquals("page?x=1#f", get("/ctx/s/encode", "JSESSIONID=" + id).value("REL"));
    }

    @Test
    void urlSessionIdIsIgnoredWithoutUrlTracking() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.COOKIE)));
        String id = get("/ctx/s/create", null).value("ID");
        assertEquals("REQ=null|S=null", get("/ctx/s/peek;jsessionid=" + id, null).body());
        assertEquals("REQ=" + id + "|S=" + id, get("/ctx/s/peek", "JSESSIONID=" + id).body());
    }

    @Test
    void sessionCookieIsIgnoredWithoutCookieTracking() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).trackingModes(EnumSet.of(SessionTrackingMode.URL)));
        String id = get("/ctx/s/create", null).value("ID");
        assertEquals("REQ=null|S=null", get("/ctx/s/peek", "JSESSIONID=" + id).body());
        assertEquals("REQ=" + id + "|S=" + id, get("/ctx/s/peek;jsessionid=" + id, null).body());
    }

    @Test
    void aClosedManagerCreatesNoSession() {
        manager = new SessionManager(new InMemorySessionStore(), new VidocqServletContext("/"), 1800);
        manager.close();
        assertThrows(IllegalStateException.class, manager::createNew);
    }

    @Test
    void endingTheCreatingAccessKeepsTheSessionNew() {
        manager = new SessionManager(new InMemorySessionStore(), new VidocqServletContext("/"), 1800);
        var s = manager.createNew();
        s.beginAccess();
        s.endAccess();
        assertTrue(s.isNew(), "the client has not joined the session yet");
        assertSame(s, manager.find(s.getId()));
        assertFalse(s.isNew());
    }

    @Test
    void zeroOrNegativeSessionTimeoutNeverExpires() throws Exception {
        deploy(WebAppModel.builder("/ctx").servlet(ops()).sessionTimeoutMinutes(0));
        assertEquals("MAX=-1", get("/ctx/s/timeout", null).body());
        tearDown();
        server = null;
        deployment = null;
        deploy(WebAppModel.builder("/ctx").servlet(ops()).sessionTimeoutMinutes(-5));
        assertEquals("MAX=-1", get("/ctx/s/timeout", null).body());
    }

    @Test
    void secureAttributeKeepsIsSecureConsistent() {
        var config = new VidocqSessionCookieConfig(new VidocqServletContext("/"));
        assertFalse(config.isSecureExplicit());
        config.setAttribute("Secure", "true");
        assertTrue(config.isSecure());
        assertTrue(config.isSecureExplicit());
        assertEquals("true", config.getAttribute("Secure"));
        config.setAttribute("Secure", "false");
        assertFalse(config.isSecure());
    }

    private SessionManager racing(HttpSessionListener destroyed,
                                  HttpSessionIdListener changed, InMemorySessionStore store) {
        var registry = new ListenerRegistry();
        registry.register(destroyed);
        registry.register(changed);
        manager = new SessionManager(store, new VidocqServletContext("/"), 1800);
        manager.setListenerRegistry(registry);
        return manager;
    }

    @Test
    void changeSessionIdIsRefusedWhileTheSessionIsBeingDestroyed() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        var inDestroy = new CountDownLatch(1);
        var destroyGate = new CountDownLatch(1);
        var store = new InMemorySessionStore();
        var m = racing(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) {
                events.add("destroyed");
                inDestroy.countDown();
                try { destroyGate.await(5, TimeUnit.SECONDS); } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            }
        }, (event, oldId) -> events.add("changed"), store);
        var s = m.createNew();
        Thread destroyer = Thread.ofVirtual().start(s::invalidate);
        assertTrue(inDestroy.await(5, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, () -> m.changeSessionId(s));
        destroyGate.countDown();
        destroyer.join(5_000);
        assertEquals(List.of("destroyed"), events, "no sessionIdChanged on a session being destroyed");
        assertEquals(0, store.size(), "no store entry left under any id");
    }

    @Test
    void anInvalidationDuringSessionIdChangedWaitsForTheListener() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        var inChange = new CountDownLatch(1);
        var changeGate = new CountDownLatch(1);
        var store = new InMemorySessionStore();
        var m = racing(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) { events.add("destroyed"); }
        }, (event, oldId) -> {
            events.add("changed");
            inChange.countDown();
            try { changeGate.await(5, TimeUnit.SECONDS); } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
        }, store);
        var s = m.createNew();
        Thread changer = Thread.ofVirtual().start(() -> m.changeSessionId(s));
        assertTrue(inChange.await(5, TimeUnit.SECONDS));
        Thread destroyer = Thread.ofVirtual().start(s::invalidate);
        SessionWaits.isBlockedOrEnded(destroyer);
        assertEquals(List.of("changed"), events, "the invalidation waits for sessionIdChanged");
        changeGate.countDown();
        changer.join(5_000);
        destroyer.join(5_000);
        assertEquals(List.of("changed", "destroyed"), events);
        assertEquals(0, store.size(), "the session is not left under its new id");
    }

    // ---- fix round 2 ----

    @Test
    void theSessionCookieWinsOverAJsessionidPathParameter() throws Exception {
        deploy(withUrlTracking(WebAppModel.builder("/ctx").servlet(ops())));
        String cookieId = get("/ctx/s/create", null).value("ID");
        String urlId = get("/ctx/s/create", null).value("ID");
        assertNotEquals(cookieId, urlId);
        var r = get("/ctx/s/source;jsessionid=" + urlId, "JSESSIONID=" + cookieId);
        assertEquals("REQ=" + cookieId + "|S=" + cookieId + "|COOKIE=true|URL=false", r.body());
        // Without a session cookie, the path parameter applies.
        assertEquals("REQ=" + urlId + "|S=" + urlId + "|COOKIE=false|URL=true",
                get("/ctx/s/source;jsessionid=" + urlId, null).body());
    }

    @Test
    void closeWaitsForAnInFlightCreationAndInvalidatesIt() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        var inCreated = new CountDownLatch(1);
        var creationGate = new CountDownLatch(1);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionCreated(HttpSessionEvent se) {
                events.add("created");
                inCreated.countDown();
                try { creationGate.await(5, TimeUnit.SECONDS); } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            }
            @Override public void sessionDestroyed(HttpSessionEvent se) { events.add("destroyed"); }
        });
        var store = new InMemorySessionStore();
        manager = new SessionManager(store, new VidocqServletContext("/"), 1800);
        manager.setListenerRegistry(registry);
        Thread creator = Thread.ofVirtual().start(manager::createNew);
        assertTrue(inCreated.await(5, TimeUnit.SECONDS));
        Thread closer = Thread.ofVirtual().start(manager::close);
        SessionWaits.isBlockedOrEnded(closer);
        assertEquals(List.of("created"), events, "close waits for the creation in flight");
        creationGate.countDown();
        creator.join(5_000);
        closer.join(5_000);
        assertEquals(List.of("created", "destroyed"), events);
        assertEquals(0, store.size(), "no session survives the close");
        assertThrows(IllegalStateException.class, manager::createNew);
    }
}

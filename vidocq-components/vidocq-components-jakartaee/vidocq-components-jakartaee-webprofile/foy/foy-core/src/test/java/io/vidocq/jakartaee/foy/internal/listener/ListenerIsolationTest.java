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
package io.vidocq.jakartaee.foy.internal.listener;

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.session.HttpSessionImpl;
import io.vidocq.jakartaee.foy.spi.session.SessionWatch;
import jakarta.servlet.ServletContextAttributeEvent;
import jakarta.servlet.ServletContextAttributeListener;
import jakarta.servlet.ServletRequestAttributeEvent;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A listener that throws keeps no other listener from hearing a session or attribute event, and the container's
 * {@link SessionWatch}es hear every session event before the application's listeners: an application listener can
 * never make the WebSocket container miss the end of a login.
 */
class ListenerIsolationTest {

    private final List<String> trace = new ArrayList<>();
    private final VidocqServletContext context = new VidocqServletContext("/");
    private final HttpSession session = new HttpSessionImpl("s1", context, null, 30);

    /** An error of the application's listener: it propagates at once, as before. */
    static final class ListenerError extends Error {
        ListenerError(String message) {
            super(message);
        }
    }

    /** Records each event under its name; throws {@code failure}, if any, from each. */
    private final class Tracing implements HttpSessionListener, HttpSessionIdListener, HttpSessionAttributeListener,
            ServletContextAttributeListener, ServletRequestAttributeListener {
        private final String name;
        private final RuntimeException failure;
        private final ListenerError error;

        Tracing(String name, RuntimeException failure) {
            this(name, failure, null);
        }

        Tracing(String name, RuntimeException failure, ListenerError error) {
            this.name = name;
            this.failure = failure;
            this.error = error;
        }

        private void heard(String event) {
            trace.add(name + "-" + event);
            if (error != null) {
                throw error;
            }
            if (failure != null) {
                throw failure;
            }
        }

        @Override public void sessionCreated(HttpSessionEvent e) { heard("created"); }
        @Override public void sessionDestroyed(HttpSessionEvent e) { heard("destroyed"); }
        @Override public void sessionIdChanged(HttpSessionEvent e, String oldId) { heard("id"); }
        @Override public void attributeAdded(HttpSessionBindingEvent e) { heard("added"); }
        @Override public void attributeRemoved(HttpSessionBindingEvent e) { heard("removed"); }
        @Override public void attributeReplaced(HttpSessionBindingEvent e) { heard("replaced"); }
        @Override public void attributeAdded(ServletContextAttributeEvent e) { heard("context-added"); }
        @Override public void attributeRemoved(ServletContextAttributeEvent e) { heard("context-removed"); }
        @Override public void attributeReplaced(ServletContextAttributeEvent e) { heard("context-replaced"); }
        @Override public void attributeAdded(ServletRequestAttributeEvent e) { heard("request-added"); }
        @Override public void attributeRemoved(ServletRequestAttributeEvent e) { heard("request-removed"); }
        @Override public void attributeReplaced(ServletRequestAttributeEvent e) { heard("request-replaced"); }
    }

    /** A watch of the container: records what it hears, throws {@code failure} from each, if any. */
    private final class Watch implements SessionWatch {
        private final String name;
        private final RuntimeException failure;

        Watch(String name, RuntimeException failure) {
            this.name = name;
            this.failure = failure;
        }

        private void heard(String event) {
            trace.add(name + "-" + event);
            if (failure != null) {
                throw failure;
            }
        }

        @Override public void sessionCreated(HttpSessionEvent e) { heard("created"); }
        @Override public void sessionDestroyed(HttpSessionEvent e) { heard("destroyed"); }
        @Override public void sessionIdChanged(HttpSessionEvent e, String oldId) { heard("id"); }
        @Override public void loggedOut(HttpSession s) { heard("logout"); }
    }

    @Test
    void aWatchHearsNoLogoutByDefault() {
        var reg = new ListenerRegistry();
        reg.register((SessionWatch) (e, oldId) -> trace.add("id"));

        reg.fireLoggedOut(session);

        assertEquals(List.of(), trace, "loggedOut does nothing unless the watch overrides it");
    }

    @Test
    void aWatchRegisteredFirstIsStillAWatch() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("application", null));
        reg.registerFirst(new Watch("watch", null));

        reg.fireSessionDestroyed(session);
        reg.fireSessionIdChanged(session, "s0");
        reg.fireLoggedOut(session);

        assertEquals(List.of("watch-destroyed", "application-destroyed", "watch-id", "application-id",
                "watch-logout"), trace);
    }

    // ---------------------------------------------------------------- session lifecycle

    @Test
    void aWatchHearsTheEndOfASessionWhateverTheApplicationListenersThrow() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("before", new IllegalStateException("before")));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("after", new IllegalArgumentException("after")));
        reg.registerFirst(new Tracing("container", null));

        var thrown = assertThrows(IllegalArgumentException.class, () -> reg.fireSessionDestroyed(session));

        assertEquals(List.of("watch-destroyed", "after-destroyed", "before-destroyed", "container-destroyed"), trace,
                "the watch first, then the application's listeners in reverse order, the container's last");
        assertEquals("after", thrown.getMessage(), "the first failure");
        assertEquals(List.of("before"), suppressed(thrown));
    }

    @Test
    void aWatchHearsAnIdChangeBeforeAThrowingListenerRegisteredFirst() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("first", new IllegalStateException("first")));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("last", null));

        var thrown = assertThrows(IllegalStateException.class, () -> reg.fireSessionIdChanged(session, "s0"));

        assertEquals(List.of("watch-id", "first-id", "last-id"), trace);
        assertEquals("first", thrown.getMessage());
    }

    @Test
    void aWatchHearsACreationBeforeAThrowingListenerRegisteredFirst() {
        var reg = new ListenerRegistry();
        reg.registerFirst(new Tracing("container", null));
        reg.register(new Tracing("first", new IllegalStateException("first")));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("last", new IllegalArgumentException("last")));

        var thrown = assertThrows(IllegalStateException.class, () -> reg.fireSessionCreated(session));

        assertEquals(List.of("watch-created", "container-created", "first-created", "last-created"), trace);
        assertEquals(List.of("last"), suppressed(thrown));
    }

    @Test
    void aWatchThatThrowsKeepsNoListenerFromHearingTheEvent() {
        var reg = new ListenerRegistry();
        reg.register(new Watch("broken", new IllegalStateException("broken")));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("application", null));

        assertThrows(IllegalStateException.class, () -> reg.fireSessionDestroyed(session));

        assertEquals(List.of("broken-destroyed", "watch-destroyed", "application-destroyed"), trace);
    }

    @Test
    void anErrorOfAnApplicationListenerPropagatesAtOnceOnceTheWatchHeardTheEnd() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("before", null));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("failing", null, new ListenerError("failing")));

        assertThrows(ListenerError.class, () -> reg.fireSessionDestroyed(session));

        assertEquals(List.of("watch-destroyed", "failing-destroyed"), trace);
    }

    @Test
    void anErrorOfAnApplicationListenerPropagatesAtOnceOnceTheWatchHeardTheIdChange() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("failing", null, new ListenerError("failing")));
        reg.register(new Watch("watch", null));
        reg.register(new Tracing("after", null));

        assertThrows(ListenerError.class, () -> reg.fireSessionIdChanged(session, "s0"));

        assertEquals(List.of("watch-id", "failing-id"), trace);
    }

    @Test
    void theWatchesAloneHearALogout() {
        var reg = new ListenerRegistry();
        reg.register(new Watch("broken", new IllegalStateException("broken")));
        reg.register(new Tracing("application", null));
        reg.register(new Watch("watch", null));

        var thrown = assertThrows(IllegalStateException.class, () -> reg.fireLoggedOut(session));

        assertEquals(List.of("broken-logout", "watch-logout"), trace);
        assertEquals("broken", thrown.getMessage());
    }

    @Test
    void aLogoutWithoutWatchIsNoop() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("application", null));

        reg.fireLoggedOut(session);

        assertEquals(List.of(), trace);
    }

    // ---------------------------------------------------------------- attributes

    @Test
    void aThrowingSessionAttributeListenerDoesNotSkipTheOthers() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("first", new IllegalStateException("first")));
        reg.register(new Tracing("second", null));

        assertThrows(IllegalStateException.class, () -> reg.fireSessionAttributeAdded(session, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireSessionAttributeReplaced(session, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireSessionAttributeRemoved(session, "a", 1));

        assertEquals(List.of("first-added", "second-added", "first-replaced", "second-replaced", "first-removed",
                "second-removed"), trace);
    }

    @Test
    void aThrowingContextAttributeListenerDoesNotSkipTheOthers() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("first", new IllegalStateException("first")));
        reg.register(new Tracing("second", null));

        assertThrows(IllegalStateException.class, () -> reg.fireContextAttributeAdded(context, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireContextAttributeReplaced(context, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireContextAttributeRemoved(context, "a", 1));

        assertEquals(List.of("first-context-added", "second-context-added", "first-context-replaced",
                "second-context-replaced", "first-context-removed", "second-context-removed"), trace);
    }

    @Test
    void aThrowingRequestAttributeListenerDoesNotSkipTheOthers() {
        var reg = new ListenerRegistry();
        reg.register(new Tracing("first", new IllegalStateException("first")));
        reg.register(new Tracing("second", null));

        assertThrows(IllegalStateException.class, () -> reg.fireRequestAttributeAdded(context, null, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireRequestAttributeReplaced(context, null, "a", 1));
        assertThrows(IllegalStateException.class, () -> reg.fireRequestAttributeRemoved(context, null, "a", 1));

        assertEquals(List.of("first-request-added", "second-request-added", "first-request-replaced",
                "second-request-replaced", "first-request-removed", "second-request-removed"), trace);
    }

    private static List<String> suppressed(Throwable thrown) {
        return java.util.Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).toList();
    }
}

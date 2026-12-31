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

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HttpSessionImplTest {

    private SessionManager manager;

    @BeforeEach
    void setUp() {
        manager = new SessionManager(new InMemorySessionStore(), new VidocqServletContext("/"), 1800);
    }

    /** BUG-20261116-02: a session id is a credential, so a failing listener's log line names only its prefix. */
    @Test
    void aFailingInvalidationListenerLogsOnlyThePrefixOfTheId() {
        var registry = new io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry();
        registry.register(new jakarta.servlet.http.HttpSessionListener() {
            @Override public void sessionDestroyed(jakarta.servlet.http.HttpSessionEvent se) {
                throw new IllegalStateException("listener failed");
            }
        });
        registry.register(new jakarta.servlet.http.HttpSessionAttributeListener() {
            @Override public void attributeRemoved(jakarta.servlet.http.HttpSessionBindingEvent event) {
                throw new IllegalStateException("listener failed");
            }
        });
        manager.setListenerRegistry(registry);
        var s = manager.createNew();
        s.setAttribute("user", "alice");
        String id = s.getId();

        List<String> warnings;
        try (var log = io.vidocq.jakartaee.foy.internal.LogCapture.of(HttpSessionImpl.class.getName())) {
            s.invalidate();
            warnings = log.warnings();
        }

        assertEquals(2, warnings.size(), warnings::toString);
        warnings.forEach(w -> assertTrue(w.contains(id.substring(0, 8)), w));
        warnings.forEach(w -> assertFalse(w.contains(id), w));
    }

    @Test
    void theMutexIsOneObjectOfTheSessionAcrossAnIdChangeAndNeverTheSession() {
        var s = manager.createNew();
        var other = manager.createNew();
        Object mutex = s.mutex();

        manager.changeSessionId(s);

        assertNotNull(mutex);
        assertSame(mutex, s.mutex(), "the same object, whatever the id becomes");
        assertNotSame(s, mutex, "not the object the application holds");
        assertNotSame(mutex, other.mutex(), "each session has its own");
    }

    @Test
    void theMutexIsNeitherAnAttributeNorANoteNorExported() {
        var s = manager.createNew();
        s.setAttribute("user", "alice");

        assertEquals(java.util.Set.of("user"), s.attributeSnapshot().keySet());
        assertTrue(s.noteSnapshot().isEmpty());
        assertFalse(s.attributeSnapshot().containsValue(s.mutex()));
    }

    @Test
    void newSessionFlagsAsNew() {
        var s = manager.createNew();
        assertTrue(s.isNew());
    }

    @Test
    void accessClearsNewFlag() {
        var s = manager.createNew();
        manager.find(s.getId());
        assertFalse(s.isNew());
    }

    @Test
    void attributesRoundTrip() {
        var s = manager.createNew();
        s.setAttribute("user", "alice");
        assertEquals("alice", s.getAttribute("user"));
    }

    @Test
    void nullValueRemovesAttribute() {
        var s = manager.createNew();
        s.setAttribute("k", "v");
        s.setAttribute("k", null);
        assertNull(s.getAttribute("k"));
    }

    @Test
    void getAttributeNamesListsAllKeys() {
        var s = manager.createNew();
        s.setAttribute("a", 1);
        s.setAttribute("b", 2);
        List<String> names = Collections.list(s.getAttributeNames());
        var expected = new ArrayList<>(List.of("a", "b"));
        expected.sort(String::compareTo);
        names.sort(String::compareTo);
        assertEquals(expected, names);
    }

    @Test
    void invalidateBlocksSubsequentAccess() {
        var s = manager.createNew();
        s.invalidate();
        assertThrows(IllegalStateException.class, () -> s.getAttribute("k"));
        assertThrows(IllegalStateException.class, s::getAttributeNames);
        assertThrows(IllegalStateException.class, s::invalidate);
    }

    @Test
    void creationTimeIsStable() {
        var s = manager.createNew();
        long ct = s.getCreationTime();
        assertEquals(ct, s.getCreationTime());
    }

    /** A value whose binding callbacks fail. */
    static final class FailingBinding implements jakarta.servlet.http.HttpSessionBindingListener {
        @Override public void valueBound(jakarta.servlet.http.HttpSessionBindingEvent event) {
            throw new IllegalStateException("bound");
        }
        @Override public void valueUnbound(jakarta.servlet.http.HttpSessionBindingEvent event) {
            throw new IllegalArgumentException("unbound");
        }
    }

    @Test
    void aFailingBindingListenerKeepsNoAttributeListenerFromHearingTheChange() {
        List<String> heard = new ArrayList<>();
        var registry = new io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry();
        registry.register(new jakarta.servlet.http.HttpSessionAttributeListener() {
            @Override public void attributeAdded(jakarta.servlet.http.HttpSessionBindingEvent e) { heard.add("added"); }
            @Override public void attributeReplaced(jakarta.servlet.http.HttpSessionBindingEvent e) {
                heard.add("replaced");
            }
            @Override public void attributeRemoved(jakarta.servlet.http.HttpSessionBindingEvent e) {
                heard.add("removed");
            }
        });
        manager.setListenerRegistry(registry);
        var s = manager.createNew();

        var first = new FailingBinding();
        var second = new FailingBinding();
        var bound = assertThrows(IllegalStateException.class, () -> s.setAttribute("a", first));
        var replaced = assertThrows(IllegalStateException.class, () -> s.setAttribute("a", second));
        assertThrows(IllegalArgumentException.class, () -> s.removeAttribute("a"));

        assertEquals("bound", bound.getMessage());
        assertEquals("unbound", replaced.getSuppressed()[0].getMessage(), "the previous value was unbound too");
        assertEquals(List.of("added", "replaced", "removed"), heard);
    }

    @Test
    void aLogoutTellsTheSessionWatches() {
        List<jakarta.servlet.http.HttpSession> loggedOut = new ArrayList<>();
        var registry = new io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry();
        registry.register(new io.vidocq.jakartaee.foy.spi.session.SessionWatch() {
            @Override public void sessionIdChanged(jakarta.servlet.http.HttpSessionEvent e, String oldId) {
                // not needed by this test
            }
            @Override public void loggedOut(jakarta.servlet.http.HttpSession session) { loggedOut.add(session); }
        });
        manager.setListenerRegistry(registry);
        var s = manager.createNew();
        s.markAuthenticated();

        s.forgetLogin();

        assertEquals(List.of(s), loggedOut);
        assertFalse(s.holdsLogin());
    }

    @Test
    void maxInactiveIntervalIsMutable() {
        var s = manager.createNew();
        s.setMaxInactiveInterval(60);
        assertEquals(60, s.getMaxInactiveInterval());
    }
}

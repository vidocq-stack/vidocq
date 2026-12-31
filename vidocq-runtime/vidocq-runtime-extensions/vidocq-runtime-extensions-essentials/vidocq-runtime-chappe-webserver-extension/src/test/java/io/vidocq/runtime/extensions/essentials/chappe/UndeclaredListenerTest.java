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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.transport.chappe.api.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261204-71: a mount on a listener nothing declares was dropped without a word, so
 * {@code vidocq.servlet.listener=nope} started an application that answered 404 everywhere.
 */
class UndeclaredListenerTest {

    private static final String LISTENERS = "vidocq.chappe.listeners";

    private ChappeServerBootstrap bootstrap;
    private LogRecords log;

    @BeforeEach
    void setUp() {
        new ChappeEngineExtension().configure(TestConfig.of(java.util.Map.of()));
        bootstrap = new ChappeServerBootstrap();
        log = new LogRecords(UndeclaredListeners.class.getName());
    }

    @AfterEach
    void tearDown() {
        log.close();
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    /** The application's listeners on free loopback ports, and {@code extra}. */
    private static FakeExtensionContext context(Map<String, String> extra) {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.chappe.listener.admin.host", "127.0.0.1",
                "vidocq.chappe.listener.admin.port", "0"));
        config.putAll(extra);
        return new FakeExtensionContext(TestConfig.of(config));
    }

    private String refusal(Map<String, String> config) {
        FakeExtensionContext context = context(config);
        var refused = assertThrows(IllegalStateException.class, () -> bootstrap.onStart(context));
        assertTrue(bootstrap.servers().isEmpty(), "nothing started");
        return refused.getMessage();
    }

    @Test
    void aMountOnAListenerNothingDeclaresFailsTheStartAndNamesTheKey() {
        ChappeMountPoint.instance().mount("nope", "/app", _ -> Response.ok("servlet"), false, 4, "vidocq.servlet");

        assertEquals("no listener is named 'nope', so what is mounted on it would never be served"
                        + " (vidocq.servlet.listener=nope). The listeners are: default, admin. Name one of them, or add"
                        + " 'nope' to vidocq.chappe.listeners, with its port in vidocq.chappe.listener.nope.port",
                refusal(Map.of(LISTENERS, "default,admin", "vidocq.servlet.listener", "nope",
                        "vidocq.rest.listener", "default")));
    }

    /** A listener with a port, but that {@code vidocq.chappe.listeners} does not list, is not started either. */
    @Test
    void everyKeyThatNamesTheListenerIsReported() {
        ChappeMountPoint.instance().mount("internal", "/api", _ -> Response.ok("rest"));

        String message = refusal(Map.of("vidocq.rest.listener", "internal",
                "vidocq.http.mount.files.listener", "internal", "vidocq.chappe.listener.internal.port", "0"));
        assertTrue(message.contains("(vidocq.http.mount.files.listener=internal, vidocq.rest.listener=internal)"),
                message);
    }

    /** A WebSocket route goes to the router, not through the mounts; an extension's own code has no key to name. */
    @Test
    void aRouteOnAListenerNothingDeclaresFailsTheStart() {
        ChappeMountPoint.instance().router("nope").get("/ping", _ -> Response.ok("pong"));

        String message = refusal(Map.of());
        assertTrue(message.startsWith("no listener is named 'nope', so what is mounted on it would never be served."
                + " The listeners are: default."), message);
    }

    @Test
    void theHttpsListenerServesTheMountsOfTheDefaultOne() {
        ChappeMountPoint.instance().mount(ChappeListener.HTTPS, "/app", _ -> Response.ok("servlet"));

        assertEquals("nothing can be mounted on the listener 'https' (vidocq.servlet.listener=https): it serves the"
                        + " mounts of the 'default' listener over TLS. Name 'default'",
                refusal(Map.of("vidocq.servlet.listener", "https")));
    }

    /** An extension that mounts on {@code default}, such as OpenAPI, must not stop an application without it. */
    @Test
    void mountsOnAnUndeclaredDefaultListenerAreAWarning() {
        ChappeMountPoint.instance().mount("/openapi", _ -> Response.ok("openapi"));
        ChappeMountPoint.instance().mount("admin", "/api", _ -> Response.ok("rest"));

        bootstrap.onStart(context(Map.of(LISTENERS, "admin")));

        assertEquals(List.of("admin"), List.copyOf(bootstrap.boundAddresses().keySet()));
        assertEquals(List.of("vidocq.chappe.listeners does not list 'default': what is mounted on it is not served"),
                log.messages(Level.WARNING));
    }

    @Test
    void anApplicationThatMountsNothingOnDefaultGetsNoWarning() {
        ChappeMountPoint.instance().mount("admin", "/api", _ -> Response.ok("rest"));

        bootstrap.onStart(context(Map.of(LISTENERS, "admin")));

        assertEquals(List.of(), log.messages(Level.WARNING));
    }
}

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
package io.vidocq.runtime.it.foyservlet;

import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.InitialContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The environment elements of {@code web.xml} in the assembled runtime, on the module path: Foy reads them, the naming
 * extension answers their names, and the start reports the one nothing answers, once.
 */
class EnvironmentElementsModulePathTest {

    private static final String HOST = "vidocq.chappe.listener.default.host";
    private static final String PORT = "vidocq.chappe.listener.default.port";

    /** The warnings of the start. */
    private static final class Warnings extends Handler {
        /** Kept strongly: JUL holds its loggers weakly. */
        private final Logger root = Logger.getLogger("");
        private final List<String> messages = new CopyOnWriteArrayList<>();

        @Override public void publish(LogRecord logRecord) {
            if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
                messages.add(String.valueOf(logRecord.getMessage()));
            }
        }
        @Override public void flush() {
            // nothing buffered
        }
        @Override public void close() {
            root.removeHandler(this);
        }
    }

    private static final Warnings WARNINGS = new Warnings();
    private static VidocqBootstrap bootstrap;
    private static String base;

    @BeforeAll
    static void boot() {
        WARNINGS.root.addHandler(WARNINGS);
        System.setProperty(HOST, "127.0.0.1");
        System.setProperty(PORT, "0");
        try (BoundPort port = BoundPort.watch()) {
            bootstrap = VidocqBootstrap.create().configure().start();
            base = "http://127.0.0.1:" + port.port();
        }
    }

    @AfterAll
    static void shutdown() {
        if (bootstrap != null) bootstrap.shutdown();
        System.clearProperty(HOST);
        System.clearProperty(PORT);
        WARNINGS.close();
    }

    @Test
    void anEntryAnswersItsNameAndTheNameLinkedToIt() throws Exception {
        assertEquals(42, new InitialContext().lookup("java:comp/env/limit"));
        assertEquals(42, new InitialContext().lookup("java:comp/env/shop/limit"));
    }

    /** As a task of Jakarta Concurrency does, on a virtual thread and on a platform one. */
    @Test
    void anotherThreadLooksTheEntryUp() throws Exception {
        try (var virtual = Executors.newVirtualThreadPerTaskExecutor();
                var platform = Executors.newSingleThreadExecutor()) {
            for (var executor : List.of(virtual, platform)) {
                assertEquals(42, executor.submit(() -> new InitialContext().lookup("java:comp/env/limit")).get());
            }
        }
    }

    @Test
    void aServletLooksTheEntryUp() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create(base + "/limit")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("200 42", response.statusCode() + " " + response.body());
        }
    }

    @Test
    void theStartReportsTheReferenceNothingAnswersOnce() {
        var about = WARNINGS.messages.stream()
                .filter(m -> m.contains("NAMING-0") || m.contains("environment elements")).toList();
        assertEquals(1, about.size(), WARNINGS.messages::toString);
        assertTrue(about.getFirst().contains("<resource-ref> java:comp/env/jdbc/lost"), about.getFirst());
    }
}

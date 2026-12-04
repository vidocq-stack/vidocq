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
package io.vidocq.cassini.internal.runtime;

import io.vidocq.cassini.spi.http.CassiniHttpAdapter;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The SE bootstrap every transport shares, on a transport without any server. */
class TransportRuntimeDelegateTest {

    /** The port the server of the test transport says it got. */
    private static final int BOUND_PORT = 4321;

    @ApplicationPath("api")
    public static class ApiApplication extends Application { }

    /** Keeps what it is started with. */
    private static final class RecordingTransport extends TransportRuntimeDelegate {
        private final AtomicBoolean stopped = new AtomicBoolean();
        private volatile BootstrapSettings settings;
        private volatile ClassLoader contextClassLoader;

        @Override protected StartedServer start(CassiniHttpAdapter engine, BootstrapSettings given) {
            settings = given;
            contextClassLoader = Thread.currentThread().getContextClassLoader();
            return new StartedServer("server", BOUND_PORT, () -> stopped.set(true));
        }
    }

    private final RecordingTransport transport = new RecordingTransport();

    private static <T> T get(CompletableFuture<T> future) throws Exception {
        return future.get(30, TimeUnit.SECONDS);
    }

    private SeBootstrap.Instance start(SeBootstrap.Configuration config) throws Exception {
        return get(transport.bootstrap(new ApiApplication(), config).toCompletableFuture());
    }

    @Test
    void the_transport_is_started_with_the_requested_settings() throws Exception {
        SeBootstrap.Instance instance = start(transport.createConfigurationBuilder()
                .host("example.org").port(8443).rootPath("root").build());

        assertEquals("example.org", transport.settings.host());
        assertEquals("example.org", transport.settings.bindAddress());
        assertEquals(8443, transport.settings.port());
        assertEquals("/root/api", transport.settings.pathPrefix());
        assertEquals("example.org", instance.configuration().host());
        assertEquals(BOUND_PORT, instance.configuration().port(), "the port the server listens on");
        assertEquals("root", instance.configuration().rootPath());
    }

    /** A configuration that gives nothing gets the defaults of Jakarta REST §5.2. */
    @Test
    void an_empty_configuration_gets_the_defaults() throws Exception {
        SeBootstrap.Instance instance = start(_ -> null);

        assertEquals("localhost", transport.settings.host());
        assertEquals("127.0.0.1", transport.settings.bindAddress());
        assertEquals(SeBootstrap.Configuration.FREE_PORT, transport.settings.port());
        assertEquals("/api", transport.settings.pathPrefix());
        assertEquals("localhost", instance.configuration().host());
        assertEquals("/", instance.configuration().rootPath());
        assertNull(instance.configuration().property("unknown"));
    }

    @Test
    void the_instance_unwraps_to_the_server_and_stops_it() throws Exception {
        SeBootstrap.Instance instance = start(transport.createConfigurationBuilder().build());

        assertEquals("server", instance.unwrap(String.class));
        assertThrows(IllegalArgumentException.class, () -> instance.unwrap(Integer.class));

        SeBootstrap.Instance.StopResult result = get(instance.stop().toCompletableFuture());
        assertTrue(transport.stopped.get());
        assertThrows(IllegalArgumentException.class, () -> result.unwrap(String.class));
    }

    /**
     * The start keeps the context class loader of its caller: the stack is found through it, and an application in a
     * class loader of its own found none from a thread of the common pool (BUG-20261204-41).
     */
    @Test
    void the_start_keeps_the_context_class_loader_of_its_caller() throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[0], before)) {
            thread.setContextClassLoader(loader);
            start(transport.createConfigurationBuilder().build());
            assertSame(loader, transport.contextClassLoader);
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    @Test
    void a_server_that_cannot_listen_fails_the_start() {
        TransportRuntimeDelegate refused = new TransportRuntimeDelegate() {
            @Override protected StartedServer start(CassiniHttpAdapter engine, BootstrapSettings settings)
                    throws IOException {
                throw new IOException("address in use");
            }
        };
        var starting = refused.bootstrap(new Application(), refused.createConfigurationBuilder().build())
                .toCompletableFuture();
        Throwable failure = assertThrows(ExecutionException.class, () -> get(starting)).getCause();
        assertInstanceOf(UncheckedIOException.class, failure);
        assertEquals("address in use", failure.getCause().getMessage());
    }
}

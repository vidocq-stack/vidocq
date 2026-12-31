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
package io.vidocq.jakartaee.cassini.internal.runtime;

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.SeBootstrap.Configuration.SSLClientAuthentication;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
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
        assertNull(transport.settings.tls());
        assertEquals("http://localhost:" + BOUND_PORT + "/", instance.configuration().baseUri().toString());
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

    /** The message of the failure of a start that must not reach the transport. */
    private String refusal(SeBootstrap.Configuration.Builder config) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> start(config.build()));
        assertNull(transport.settings, "no server is started");
        return assertInstanceOf(IllegalArgumentException.class, failure.getCause()).getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "http"})
    void http_is_served_without_tls(String protocol) throws Exception {
        start(transport.createConfigurationBuilder().protocol(protocol)
                .sslClientAuthentication(SSLClientAuthentication.MANDATORY).build());
        assertNull(transport.settings.tls());
    }

    /** HTTPS that cannot be served fails the start, it is never served as HTTP (BUG-20261204-40). */
    @ParameterizedTest
    @ValueSource(strings = {"FTP", "", "HTTP/2", "TLS"})
    void an_unknown_protocol_is_refused(String protocol) {
        String message = refusal(transport.createConfigurationBuilder().protocol(protocol));
        assertTrue(message.contains("'" + protocol + "' is not supported"), message);
    }

    @Test
    void a_context_that_is_not_initialized_is_refused() throws Exception {
        String message = refusal(transport.createConfigurationBuilder().protocol("https")
                .sslContext(SSLContext.getInstance("TLS")));
        assertTrue(message.contains("the given SSLContext"), message);
        assertTrue(message.contains("not initialized"), message);
    }

    @Test
    void a_context_without_a_certificate_is_refused() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[0], new TrustManager[0], null);
        String message = refusal(transport.createConfigurationBuilder().protocol("HTTPS").sslContext(context));
        assertTrue(message.contains("the given SSLContext"), message);
        assertTrue(message.contains("a certificate"), message);
    }

    /** The default context of this JVM has no certificate. */
    @Test
    void the_default_context_is_used_when_none_is_given() {
        String message = refusal(transport.createConfigurationBuilder().protocol("HTTPS"));
        assertTrue(message.contains("SSLContext.getDefault()"), message);
    }

    @Test
    void a_property_of_another_type_is_refused() {
        String context = refusal(transport.createConfigurationBuilder().protocol("HTTPS")
                .property(SeBootstrap.Configuration.SSL_CONTEXT, "keystore.p12"));
        assertTrue(context.contains(SeBootstrap.Configuration.SSL_CONTEXT), context);
        String authentication = refusal(transport.createConfigurationBuilder().protocol("HTTPS")
                .property(SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION, "MANDATORY"));
        assertTrue(authentication.contains(SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION), authentication);
        String protocol = refusal(transport.createConfigurationBuilder()
                .property(SeBootstrap.Configuration.PROTOCOL, 443));
        assertTrue(protocol.contains("'443'"), protocol);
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

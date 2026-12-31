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
package io.vidocq.jakartaee.cassini.chappe;

import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.SeBootstrap.Configuration.SSLClientAuthentication;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code SeBootstrap} with {@code protocol("HTTPS")} on the Chappe transport serves HTTPS, or does not start
 * (BUG-20261204-40): it served plain HTTP behind an {@code https} base URI.
 */
class ChappeSeBootstrapHttpsTest {

    private static SSLContext server;
    private static SSLContext trustedClient;
    private static SSLContext anonymousClient;

    @Path("secure")
    public static class SecureResource {
        @GET
        public String secure(@Context UriInfo uriInfo, @Context SecurityContext security) {
            return uriInfo.getBaseUri() + " " + security.isSecure();
        }
    }

    @ApplicationPath("api")
    public static class SecureApplication extends Application {
        @Override public Set<Class<?>> getClasses() { return Set.of(SecureResource.class); }
    }

    @BeforeAll
    static void certificates(@TempDir java.nio.file.Path dir) throws Exception {
        KeyStore serverKeys = TlsTestSupport.selfSigned(dir, "server");
        KeyStore clientKeys = TlsTestSupport.selfSigned(dir, "client");
        server = TlsTestSupport.context(serverKeys, clientKeys);
        trustedClient = TlsTestSupport.context(clientKeys, serverKeys);
        anonymousClient = TlsTestSupport.context(null, serverKeys);
    }

    private static SeBootstrap.Configuration.Builder https() {
        return SeBootstrap.Configuration.builder().protocol("HTTPS").port(SeBootstrap.Configuration.FREE_PORT);
    }

    private static CompletableFuture<SeBootstrap.Instance> starting(SeBootstrap.Configuration config) {
        return new ChappeRuntimeDelegate().bootstrap(new SecureApplication(), config).toCompletableFuture();
    }

    private static SeBootstrap.Instance start(SeBootstrap.Configuration config) throws Exception {
        return starting(config).get(30, TimeUnit.SECONDS);
    }

    private static void stop(SeBootstrap.Instance instance) throws Exception {
        instance.stop().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static TlsTestSupport.Reply get(SSLContext client, SeBootstrap.Instance instance) throws IOException {
        return TlsTestSupport.get(client, instance.configuration().port(), "/api/secure");
    }

    /** The failure of a start that must not succeed; an instance that started anyway is stopped. */
    private static Throwable startFailure(SeBootstrap.Configuration config) throws Exception {
        CompletableFuture<SeBootstrap.Instance> starting = starting(config);
        try {
            return assertThrows(ExecutionException.class, () -> starting.get(30, TimeUnit.SECONDS)).getCause();
        } finally {
            if (!starting.isCompletedExceptionally()) stop(starting.join());
        }
    }

    @Test
    void https_is_served_with_the_given_context() throws Exception {
        SeBootstrap.Instance instance = start(https().sslContext(server).rootPath("root").build());
        try {
            int port = instance.configuration().port();
            TlsTestSupport.Reply reply = TlsTestSupport.get(trustedClient, port, "/root/api/secure");
            assertTrue(reply.response().startsWith("HTTP/1.1 200"), reply.response());
            assertEquals("https://localhost:" + port + "/root/api/ true", reply.body());
            assertFalse(reply.sentCertificate(), "no client certificate is asked for by default");
            assertEquals("https://localhost:" + port + "/root", instance.configuration().baseUri().toString());
            assertSame(server, instance.configuration().sslContext());
            assertEquals(SSLClientAuthentication.NONE, instance.configuration().sslClientAuthentication());
        } finally {
            stop(instance);
        }
    }

    @Test
    void an_https_instance_never_answers_plain_http() throws Exception {
        SeBootstrap.Instance instance = start(https().sslContext(server).build());
        try (Socket socket = new Socket(InetAddress.ofLiteral("127.0.0.1"), instance.configuration().port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("GET /api/secure HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            assertFalse(answer(socket).contains("200"), "a plain HTTP request reached the application");
        } finally {
            stop(instance);
        }
    }

    /** What the server sent before it closed the connection, nothing when it reset it. */
    private static String answer(Socket socket) {
        try {
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        } catch (IOException _) {
            return "";
        }
    }

    @Test
    void an_optional_client_certificate_is_asked_for_but_not_required() throws Exception {
        SeBootstrap.Instance instance = start(https().sslContext(server)
                .sslClientAuthentication(SSLClientAuthentication.OPTIONAL).build());
        try {
            TlsTestSupport.Reply anonymous = get(anonymousClient, instance);
            assertTrue(anonymous.response().startsWith("HTTP/1.1 200"), anonymous.response());
            TlsTestSupport.Reply trusted = get(trustedClient, instance);
            assertTrue(trusted.response().startsWith("HTTP/1.1 200"), trusted.response());
            assertTrue(trusted.sentCertificate(), "the server asked for the certificate");
        } finally {
            stop(instance);
        }
    }

    @Test
    void a_mandatory_client_certificate_is_required() throws Exception {
        SeBootstrap.Instance instance = start(https().sslContext(server)
                .sslClientAuthentication(SSLClientAuthentication.MANDATORY).build());
        try {
            assertThrows(IOException.class, () -> {
                // TLS 1.3: the client learns of the refusal when it reads
                String response = get(anonymousClient, instance).response();
                if (response.isEmpty()) throw new IOException("connection closed without a response");
            });
            TlsTestSupport.Reply trusted = get(trustedClient, instance);
            assertTrue(trusted.response().startsWith("HTTP/1.1 200"), trusted.response());
            assertEquals(SSLClientAuthentication.MANDATORY, instance.configuration().sslClientAuthentication());
        } finally {
            stop(instance);
        }
    }

    @Test
    void an_unknown_protocol_fails_the_start() throws Exception {
        Throwable failure = startFailure(SeBootstrap.Configuration.builder().protocol("FTP").port(0).build());
        assertTrue(failure.getMessage().contains("FTP"), failure.toString());
    }

    /** Without a context, HTTPS is served with {@code SSLContext.getDefault()}, the default of Jakarta REST. */
    @Test
    void https_without_a_context_is_served_with_the_default_one() throws Exception {
        SSLContext before = SSLContext.getDefault();
        SSLContext.setDefault(server);
        try {
            SeBootstrap.Instance instance = start(https().build());
            try {
                assertTrue(get(anonymousClient, instance).response().startsWith("HTTP/1.1 200"));
                assertSame(server, instance.configuration().sslContext());
            } finally {
                stop(instance);
            }
        } finally {
            SSLContext.setDefault(before);
        }
    }

    /** The default context has no certificate in this JVM. */
    @Test
    void https_without_any_certificate_fails_the_start() throws Exception {
        Throwable failure = startFailure(https().build());
        assertTrue(failure.getMessage().contains("certificate"), failure.toString());
    }
}

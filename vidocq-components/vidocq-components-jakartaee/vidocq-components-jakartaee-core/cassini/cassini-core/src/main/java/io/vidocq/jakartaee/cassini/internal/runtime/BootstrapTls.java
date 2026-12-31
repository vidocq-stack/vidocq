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

import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.SeBootstrap.Configuration.SSLClientAuthentication;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * The TLS side of an SE bootstrap. What cannot be served as requested fails the start: HTTPS never falls back to plain
 * HTTP (BUG-20261204-40).
 *
 * @param context              the context the server takes its certificate and its trust managers from
 * @param clientAuthentication whether clients are asked for a certificate
 */
public record BootstrapTls(SSLContext context, SSLClientAuthentication clientAuthentication) {

    private static final String HTTP = "HTTP";
    private static final String HTTPS = "HTTPS";

    /**
     * What {@code properties} asks for, null for {@code HTTP}, the default protocol. With {@code HTTPS}, the defaults of
     * Jakarta REST are {@link SSLContext#getDefault()} and {@link SSLClientAuthentication#NONE}.
     *
     * @param host the host the server is started for
     * @throws IllegalArgumentException when it cannot be served
     */
    static BootstrapTls of(Map<String, Object> properties, String host) {
        Object protocol = properties.getOrDefault(SeBootstrap.Configuration.PROTOCOL, HTTP);
        if (protocol instanceof String name && HTTP.equalsIgnoreCase(name)) return null;
        if (!(protocol instanceof String name && HTTPS.equalsIgnoreCase(name))) {
            throw new IllegalArgumentException(
                    "SeBootstrap: the protocol '" + protocol + "' is not supported; HTTP and HTTPS are");
        }
        SSLClientAuthentication authentication = property(properties,
                SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION, SSLClientAuthentication.class);
        SSLContext given = property(properties, SeBootstrap.Configuration.SSL_CONTEXT, SSLContext.class);
        SSLContext context = given != null ? given : defaultContext();
        try {
            answerClientHello(context, host);
        } catch (GeneralSecurityException | SSLException | RuntimeException e) {
            throw new IllegalArgumentException("SeBootstrap: HTTPS cannot be served with "
                    + (given != null ? "the given SSLContext" : "SSLContext.getDefault(), used since none is given")
                    + ": it must be initialized with a key manager that has a certificate and its private key ("
                    + e.getMessage() + ")", e);
        }
        return new BootstrapTls(context, authentication != null ? authentication : SSLClientAuthentication.NONE);
    }

    private static <T> T property(Map<String, Object> properties, String name, Class<T> type) {
        Object value = properties.get(name);
        if (value == null || type.isInstance(value)) return type.cast(value);
        throw new IllegalArgumentException("SeBootstrap: the property " + name + " is a "
                + value.getClass().getName() + ", not a " + type.getName());
    }

    private static SSLContext defaultContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("SeBootstrap: HTTPS needs an SSLContext: none is given and"
                    + " SSLContext.getDefault() cannot be created (" + e.getMessage() + ")", e);
        }
    }

    /**
     * Answers the first message of a TLS client in memory: the server picks its certificate there, so a context that has
     * none fails here as it would for every client. A context tells nothing about its key managers otherwise.
     */
    private static void answerClientHello(SSLContext context, String host)
            throws GeneralSecurityException, SSLException {
        SSLEngine server = context.createSSLEngine();
        server.setUseClientMode(false);
        // The client never gets to check the server: it only writes its first message, which offers TLS 1.3 and 1.2.
        SSLContext clients = SSLContext.getInstance("TLSv1.3");
        clients.init(new KeyManager[0], new TrustManager[0], null);
        SSLEngine client = clients.createSSLEngine(host, SeBootstrap.Configuration.FREE_PORT);
        client.setUseClientMode(true);

        ByteBuffer nothing = ByteBuffer.allocate(0);
        ByteBuffer clientHello = ByteBuffer.allocate(client.getSession().getPacketBufferSize());
        client.wrap(nothing, clientHello);
        server.unwrap(clientHello.flip(), ByteBuffer.allocate(server.getSession().getApplicationBufferSize()));
        for (Runnable task = server.getDelegatedTask(); task != null; task = server.getDelegatedTask()) {
            task.run();
        }
        server.wrap(nothing, ByteBuffer.allocate(server.getSession().getPacketBufferSize()));
    }
}

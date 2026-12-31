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
import jakarta.ws.rs.core.Application;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a transport starts its server with, read once from a {@link SeBootstrap.Configuration} for every transport.
 *
 * @param host       the requested host, {@code localhost} (the default of Jakarta REST §5.2) when none is requested
 * @param port       the requested port, {@link SeBootstrap.Configuration#FREE_PORT} when none (or 0) is requested: the
 *                   server then binds a free port itself, since a port picked beforehand could be taken before the bind
 *                   (CASSINI-049)
 * @param pathPrefix the path the application is served under, see {@link PathPrefix}
 * @param tls        how to serve HTTPS, or null to serve HTTP
 * @param properties the requested standard properties, with the defaults of the specification
 */
public record BootstrapSettings(String host, int port, String pathPrefix, BootstrapTls tls,
                                Map<String, Object> properties) {

    private static final String LOCALHOST = "localhost";
    private static final String LOOPBACK = "127.0.0.1";

    private static final List<String> STANDARD_PROPERTIES = List.of(
            SeBootstrap.Configuration.PROTOCOL,
            SeBootstrap.Configuration.HOST,
            SeBootstrap.Configuration.PORT,
            SeBootstrap.Configuration.ROOT_PATH,
            SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION,
            SeBootstrap.Configuration.SSL_CONTEXT);

    /**
     * The settings {@code application} is started with when {@code requested} is asked for.
     *
     * @throws IllegalArgumentException when the protocol or its TLS settings cannot be served
     */
    static BootstrapSettings of(Application application, SeBootstrap.Configuration requested) {
        Map<String, Object> properties = new HashMap<>();
        for (String name : STANDARD_PROPERTIES) {
            Object value = requested.property(name);
            if (value != null) properties.put(name, value);
        }
        String host = properties.get(SeBootstrap.Configuration.HOST) instanceof String h && !h.isBlank() ? h : LOCALHOST;
        int port = properties.get(SeBootstrap.Configuration.PORT) instanceof Number n && n.intValue() > 0
                ? n.intValue() : SeBootstrap.Configuration.FREE_PORT;
        properties.putIfAbsent(SeBootstrap.Configuration.ROOT_PATH, "/");
        String rootPath = (String) properties.get(SeBootstrap.Configuration.ROOT_PATH);
        BootstrapTls tls = BootstrapTls.of(properties, host);
        properties.putIfAbsent(SeBootstrap.Configuration.PROTOCOL, "HTTP");
        if (tls != null) {
            properties.put(SeBootstrap.Configuration.SSL_CONTEXT, tls.context());
            properties.put(SeBootstrap.Configuration.SSL_CLIENT_AUTHENTICATION, tls.clientAuthentication());
        }
        return new BootstrapSettings(host, port, PathPrefix.of(rootPath, application), tls, Map.copyOf(properties));
    }

    /**
     * The address to bind: {@code localhost} is the loopback address of {@code 127.0.0.1}, where the clients of
     * {@code localhost} and {@code 127.0.0.1} reach the server whatever the name resolves to first; any other host is
     * bound as given, {@code 0.0.0.0} on every address (BUG-20261123-52, BUG-20261123-63).
     */
    public String bindAddress() {
        return LOCALHOST.equalsIgnoreCase(host) ? LOOPBACK : host;
    }

    /** The configuration of the started instance: what was requested, with the port the server listens on. */
    SeBootstrap.Configuration effective(int actualPort) {
        Map<String, Object> effective = new HashMap<>(properties);
        effective.put(SeBootstrap.Configuration.HOST, host);
        effective.put(SeBootstrap.Configuration.PORT, actualPort);
        return new CassiniRuntimeDelegate.CassiniBootstrapConfig(Map.copyOf(effective));
    }
}

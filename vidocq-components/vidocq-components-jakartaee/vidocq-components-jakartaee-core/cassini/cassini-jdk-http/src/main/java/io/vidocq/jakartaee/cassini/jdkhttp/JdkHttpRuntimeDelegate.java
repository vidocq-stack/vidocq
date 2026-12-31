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
package io.vidocq.jakartaee.cassini.jdkhttp;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.vidocq.jakartaee.cassini.internal.runtime.BootstrapSettings;
import io.vidocq.jakartaee.cassini.internal.runtime.BootstrapTls;
import io.vidocq.jakartaee.cassini.internal.runtime.TransportRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;

import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * {@link jakarta.ws.rs.ext.RuntimeDelegate} for the JDK HttpServer transport:
 * {@link TransportRuntimeDelegate} does everything but starting the JDK {@link HttpServer}.
 */
public final class JdkHttpRuntimeDelegate extends TransportRuntimeDelegate {

    @Override
    protected StartedServer start(CassiniHttpAdapter engine, BootstrapSettings settings) throws IOException {
        // "localhost" binds the loopback address only: on macOS a bind of every address, even on port 0, can land
        // beside a listener on 127.0.0.1, which then keeps the clients of 127.0.0.1.
        InetSocketAddress address = new InetSocketAddress(settings.bindAddress(), settings.port());
        HttpServer server = settings.tls() == null ? HttpServer.create(address, 0) : https(address, settings.tls());
        new JdkHttpAdapter(engine, settings.pathPrefix()).start(server);
        return new StartedServer(server, server.getAddress().getPort(), () -> server.stop(0));
    }

    private static HttpsServer https(InetSocketAddress address, BootstrapTls tls) throws IOException {
        HttpsServer server = HttpsServer.create(address, 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.context()) {
            @Override public void configure(HttpsParameters connection) {
                SSLParameters parameters = getSSLContext().getDefaultSSLParameters();
                switch (tls.clientAuthentication()) {
                    case NONE -> parameters.setNeedClientAuth(false); // clears "want" too
                    case OPTIONAL -> parameters.setWantClientAuth(true);
                    case MANDATORY -> parameters.setNeedClientAuth(true);
                }
                connection.setSSLParameters(parameters);
            }
        });
        return server;
    }
}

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
package io.vidocq.cassini.jdkhttp;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.cassini.internal.runtime.BootstrapSettings;
import io.vidocq.cassini.internal.runtime.TransportRuntimeDelegate;
import io.vidocq.cassini.spi.http.CassiniHttpAdapter;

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
        HttpServer server = new JdkHttpAdapter(engine, settings.pathPrefix())
                .serve(new InetSocketAddress(settings.bindAddress(), settings.port()));
        return new StartedServer(server, server.getAddress().getPort(), () -> server.stop(0));
    }
}

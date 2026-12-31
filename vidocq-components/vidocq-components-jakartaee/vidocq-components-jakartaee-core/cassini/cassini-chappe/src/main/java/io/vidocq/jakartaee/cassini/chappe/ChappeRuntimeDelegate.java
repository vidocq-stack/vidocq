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

import io.vidocq.jakartaee.cassini.internal.runtime.BootstrapSettings;
import io.vidocq.jakartaee.cassini.internal.runtime.BootstrapTls;
import io.vidocq.jakartaee.cassini.internal.runtime.PathPrefix;
import io.vidocq.jakartaee.cassini.internal.runtime.TransportRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;
import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.ForwardingRequest;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

/**
 * Cassini {@link jakarta.ws.rs.ext.RuntimeDelegate} providing SE bootstrap
 * through Chappe: {@link TransportRuntimeDelegate} does everything but starting the Chappe {@link Server}.
 */
public final class ChappeRuntimeDelegate extends TransportRuntimeDelegate {

    @Override
    protected StartedServer start(CassiniHttpAdapter engine, BootstrapSettings settings) {
        Server.Builder builder = Server.builder()
                .host(settings.bindAddress())
                .port(settings.port())
                .handler(below(settings.pathPrefix(), new ChappeHttpAdapter(engine)));
        BootstrapTls tls = settings.tls();
        if (tls != null) builder.tls(tls.context(), clientAuth(tls));
        Server server = builder.build();
        server.start();
        return new StartedServer(server, server.port(), () -> stop(server));
    }

    private static ClientAuth clientAuth(BootstrapTls tls) {
        return switch (tls.clientAuthentication()) {
            case NONE -> ClientAuth.NONE;
            case OPTIONAL -> ClientAuth.WANT;
            case MANDATORY -> ClientAuth.NEED;
        };
    }

    private static void stop(Server server) {
        try {
            server.stop();
        } catch (RuntimeException _) {
            // stopping is best effort: the instance is discarded anyway
        }
    }

    /** {@code handler} for the paths below {@code prefix}, 404 for the others. */
    private static Handler below(String prefix, Handler handler) {
        if (prefix.isEmpty()) return handler;
        return request -> {
            String path = PathPrefix.below(prefix, request.path());
            return path == null
                    ? Response.builder().status(StatusCode.NOT_FOUND).body(Body.empty()).build()
                    : handler.handle(new PrefixedRequest(request, prefix, path));
        };
    }

    /**
     * A request below the prefix of the application. The rest is the request received, its attributes, its TLS session
     * and its disconnect watch included (CASSINI-002).
     */
    private record PrefixedRequest(Request delegate, String contextPath, String pathInfo)
            implements ForwardingRequest {

        @Override public String path() { return pathInfo; }
    }
}

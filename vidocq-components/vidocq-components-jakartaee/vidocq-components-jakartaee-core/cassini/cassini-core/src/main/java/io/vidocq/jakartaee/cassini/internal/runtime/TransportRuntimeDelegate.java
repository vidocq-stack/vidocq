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
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The {@link jakarta.ws.rs.ext.RuntimeDelegate} of a transport that starts an HTTP server ({@code cassini-chappe},
 * {@code cassini-jdk-http}): the SE bootstrap of Jakarta REST §5.2, where the transport only starts its server.
 *
 * <p>With two transports, {@link jakarta.ws.rs.SeBootstrap} starts the first one {@link java.util.ServiceLoader} finds:
 * the first of the class path, an unspecified one of the module path. The system property
 * {@code jakarta.ws.rs.ext.RuntimeDelegate} does not choose, since the API reads it only when it finds no service;
 * {@code RuntimeDelegate.setInstance(new JdkHttpRuntimeDelegate())} does.
 */
public abstract class TransportRuntimeDelegate extends CassiniRuntimeDelegate {

    /**
     * A started server.
     *
     * @param handle the server itself, what {@link SeBootstrap.Instance#unwrap} gives
     * @param port   the port it listens on
     * @param stop   stops it
     */
    public record StartedServer(Object handle, int port, Runnable stop) {
    }

    /**
     * Starts the server of this transport.
     *
     * @param engine   the application, which answers the requests below {@link BootstrapSettings#pathPrefix}
     * @param settings what the server is started with
     * @throws IOException when the server cannot listen
     */
    protected abstract StartedServer start(CassiniHttpAdapter engine, BootstrapSettings settings) throws IOException;

    /** Starts on a virtual thread, which keeps the context class loader of the caller: the stack is found through it. */
    @Override
    public final CompletionStage<SeBootstrap.Instance> bootstrap(Application application,
                                                                 SeBootstrap.Configuration config) {
        return CompletableFuture.supplyAsync(() -> startInstance(application, config),
                start -> Thread.ofVirtual().name("cassini-bootstrap").start(start));
    }

    private SeBootstrap.Instance startInstance(Application application, SeBootstrap.Configuration requested) {
        BootstrapSettings settings = BootstrapSettings.of(application, requested);
        CassiniStack stack = CassiniStack.builder().application(application).build();
        try {
            StartedServer server = start(stack.adapter(), settings);
            return new StartedInstance(server, settings.effective(server.port()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record StartedInstance(StartedServer server, SeBootstrap.Configuration configuration)
            implements SeBootstrap.Instance {

        @Override public CompletionStage<StopResult> stop() {
            return CompletableFuture.supplyAsync(() -> {
                server.stop().run();
                return new StopResult() {
                    @Override public <T> T unwrap(Class<T> nativeClass) {
                        throw new IllegalArgumentException();
                    }
                };
            });
        }

        @Override public <T> T unwrap(Class<T> nativeClass) {
            if (nativeClass.isInstance(server.handle())) return nativeClass.cast(server.handle());
            throw new IllegalArgumentException("Cannot unwrap to " + nativeClass);
        }
    }
}

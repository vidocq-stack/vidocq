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
package io.vidocq.transport.chappe.api.settings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.vidocq.transport.chappe.api.Server;

/**
 * The servers of {@link ServerSettings#listen}, one per listener, started and stopped together.
 *
 * <pre>{@code
 * try (Listeners listeners = ServerSettings.read(ChappeSettings.load()).listen(router)) {
 *     listeners.start();
 *     // ...
 * } // stopped
 * }</pre>
 */
public final class Listeners implements AutoCloseable {

    private final Map<String, Server> servers;

    Listeners(Map<String, Server> servers) {
        this.servers = servers;
    }

    /** The names of the listeners, in the order they start. */
    public List<String> names() {
        return List.copyOf(servers.keySet());
    }

    /** The server of a listener; empty when the settings have no such listener. */
    public Optional<Server> server(String listenerName) {
        return Optional.ofNullable(servers.get(listenerName));
    }

    /**
     * Starts every server, in order. When one fails to start, those already started are stopped and its failure is
     * thrown.
     */
    public void start() {
        List<Server> started = new ArrayList<>();
        try {
            for (Server server : servers.values()) {
                server.start();
                started.add(server);
            }
        } catch (RuntimeException failed) {
            started.reversed().forEach(Server::stop);
            throw failed;
        }
    }

    /** Stops every server, the last started first. */
    public void stop() {
        new ArrayList<>(servers.values()).reversed().forEach(Server::stop);
    }

    /** Equivalent to {@link #stop()}. */
    @Override
    public void close() {
        stop();
    }

    /** The port a listener bound, {@code -1} when it does not run. */
    int port(String listenerName) {
        Server server = servers.get(listenerName);
        return server != null && server.isRunning() ? server.port() : -1;
    }
}

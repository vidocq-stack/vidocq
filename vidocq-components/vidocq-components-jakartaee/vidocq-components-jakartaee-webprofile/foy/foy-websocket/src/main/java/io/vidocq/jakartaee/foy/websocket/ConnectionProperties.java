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
package io.vidocq.jakartaee.foy.websocket;

import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The user properties of one connection: a copy of the ones its configuration was registered with, which the
 * application then changes. Once the connection is open, the map also answers {@link #REMOTE_ADDRESS} and
 * {@link #LOCAL_ADDRESS}, which Atmosphere reads, unless the application gave them a value. They are answered only: the
 * map neither counts nor lists them, since it holds what the application put in it and nothing else (the TCK counts
 * its entries).
 */
final class ConnectionProperties {

    static final String REMOTE_ADDRESS = "jakarta.websocket.endpoint.remoteAddress";
    static final String LOCAL_ADDRESS = "jakarta.websocket.endpoint.localAddress";

    private final Map<String, Object> addresses = new ConcurrentHashMap<>();
    private final Map<String, Object> properties;

    ConnectionProperties(Map<String, Object> registered) {
        this.properties = Collections.synchronizedMap(new AnsweringMap(registered, addresses));
    }

    /** The properties: mutable, safe to use from any thread. */
    Map<String, Object> map() {
        return properties;
    }

    /** The connection is open between these addresses; {@code null} for one that is not known. */
    void opened(InetSocketAddress remote, InetSocketAddress local) {
        if (remote != null) {
            addresses.put(REMOTE_ADDRESS, remote);
        }
        if (local != null) {
            addresses.put(LOCAL_ADDRESS, local);
        }
    }

    /** A map that answers a few more keys than it holds. */
    private static final class AnsweringMap extends HashMap<String, Object> {

        private static final long serialVersionUID = 1L;

        private final transient Map<String, Object> answers;

        AnsweringMap(Map<String, Object> content, Map<String, Object> answers) {
            super(content);
            this.answers = answers;
        }

        @Override
        public Object get(Object key) {
            return getOrDefault(key, null);
        }

        @Override
        public Object getOrDefault(Object key, Object defaultValue) {
            if (containsKey(key) || key == null) {
                return super.getOrDefault(key, defaultValue);
            }
            return answers.getOrDefault(key, defaultValue);
        }

        /** As any map: what it holds. */
        @Override
        public boolean equals(Object other) {
            return super.equals(other);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }
}

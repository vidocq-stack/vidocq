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

import java.util.Optional;

/**
 * One listener of the settings: where it binds, and what it speaks.
 *
 * <p>The listeners are those {@code listeners} names, {@value #DEFAULT} alone when it is not set. Each binds
 * {@code listener.<name>.host} (all addresses by default) and {@code listener.<name>.port}, which only
 * {@value #DEFAULT} may leave out (8080); {@code http.host} and {@code http.port} are aliases of the keys of
 * {@value #DEFAULT}. A listener with key material of its own, {@code listener.<name>.tls.*}, speaks TLS. The
 * {@value #HTTPS} listener is the one of {@code https.*} and {@code tls.*}: it serves over TLS what {@value #DEFAULT}
 * serves.</p>
 */
public final class ListenerSettings {

    /** The name of the listener an application has without naming any. */
    public static final String DEFAULT = "default";

    /** The name of the listener of {@code https.*} and {@code tls.*}. */
    public static final String HTTPS = "https";

    private final String name;
    private final String host;
    private final int port;
    private final TlsSettings tls;

    ListenerSettings(String name, String host, int port, TlsSettings tls) {
        this.name = name;
        this.host = host;
        this.port = port;
        this.tls = tls;
    }

    /** Its name: {@value #DEFAULT}, {@value #HTTPS}, or the one {@code listeners} gives it. */
    public String name() {
        return name;
    }

    /** The address it binds. */
    public String host() {
        return host;
    }

    /** The port it binds, {@code 0} for a free one. */
    public int port() {
        return port;
    }

    /** What it speaks over TLS; empty for a listener of plain HTTP. */
    public Optional<TlsSettings> tls() {
        return Optional.ofNullable(tls);
    }

    @Override
    public String toString() {
        return name + " " + (tls == null ? "http" : HTTPS) + "://" + host + ":" + port;
    }
}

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
package io.vidocq.jakartaee.cassini.client.internal;

/**
 * What a call waits for, in milliseconds; {@code 0} switches a bound off.
 *
 * <ul>
 *   <li>{@code connectMs}: the connection. The {@code connectTimeout} of the builder; 30 s when it is not set.</li>
 *   <li>{@code headersMs}: the response headers, from the sending of the request. The client property
 *       {@value #HEADERS_TIMEOUT}, else the {@code readTimeout} of the builder, else 30 s.</li>
 *   <li>{@code bodyIdleMs}: the silence between two pieces of the response body, not applied to an event stream
 *       ({@code text/event-stream}), which stays silent between its events. The client property
 *       {@value #BODY_IDLE_TIMEOUT}, else the {@code readTimeout} of the builder, else 60 s.</li>
 *   <li>{@code callMs}: the whole call, headers and body together. The client property {@value #CALL_TIMEOUT};
 *       no default.</li>
 * </ul>
 *
 * <p>A property is the client's ({@code ClientBuilder.property}, or set on a target), else the system property of the
 * same name; it is a number of milliseconds, a number given as text included; a value that is no number of zero or
 * more is ignored. The client read every response with no bound on the connection, the headers or the body, so a
 * server that accepted the connection and said nothing held the call, and its virtual thread, forever.
 */
record ClientTimeouts(long connectMs, long headersMs, long bodyIdleMs, long callMs) {

    /** The property of the wait for the response headers, in milliseconds. */
    static final String HEADERS_TIMEOUT = "io.vidocq.cassini.client.headersTimeout";
    /** The property of the silence between two pieces of the response body, in milliseconds. */
    static final String BODY_IDLE_TIMEOUT = "io.vidocq.cassini.client.bodyIdleTimeout";
    /** The property of the whole call, in milliseconds. */
    static final String CALL_TIMEOUT = "io.vidocq.cassini.client.callTimeout";

    static final long DEFAULT_CONNECT_MS = 30_000;
    static final long DEFAULT_HEADERS_MS = 30_000;
    static final long DEFAULT_BODY_IDLE_MS = 60_000;

    static ClientTimeouts of(CassiniClientConfiguration configuration) {
        long connect = configuration.getConnectTimeoutMs();
        long read = configuration.getReadTimeoutMs();
        return new ClientTimeouts(
                connect >= 0 ? connect : DEFAULT_CONNECT_MS,
                setting(configuration, HEADERS_TIMEOUT, read >= 0 ? read : DEFAULT_HEADERS_MS),
                setting(configuration, BODY_IDLE_TIMEOUT, read >= 0 ? read : DEFAULT_BODY_IDLE_MS),
                setting(configuration, CALL_TIMEOUT, 0));
    }

    /** The wait for the response headers: the shorter of the headers timeout and the call deadline, 0 for neither. */
    long headersWaitMs() {
        if (headersMs == 0) return callMs;
        return callMs == 0 ? headersMs : Math.min(headersMs, callMs);
    }

    private static long setting(CassiniClientConfiguration configuration, String name, long fallback) {
        Object configured = configuration.getProperty(name);
        if (configured == null) configured = System.getProperty(name);
        long value = -1;
        if (configured instanceof Number n) {
            value = n.longValue();
        } else if (configured != null) {
            try {
                value = Long.parseLong(configured.toString().trim());
            } catch (NumberFormatException _) {
                // ignored, as a value that is no number of zero or more
            }
        }
        return value >= 0 ? value : fallback;
    }
}

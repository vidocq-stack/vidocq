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
package io.vidocq.microprofile.cyrano.internal;

/**
 * What a call waits for, in milliseconds, after the connection (see {@link CyranoHttpTransport#DEFAULT_CONNECT_TIMEOUT_MS});
 * {@code 0} switches a wait off.
 *
 * <ul>
 *   <li>{@code headersMs}: the response headers, from the sending of the request. The client property
 *       {@value #HEADERS_TIMEOUT_PROPERTY}, else the {@code readTimeout} of the client, else 30 s.</li>
 *   <li>{@code bodyIdleMs}: the silence between two pieces of the response body, not applied to a response of
 *       {@code text/event-stream}, which stays silent between its events. The client property
 *       {@value #BODY_IDLE_TIMEOUT_PROPERTY}, else the {@code readTimeout} of the client, else 60 s.</li>
 *   <li>{@code callMs}: the whole call, headers and body together, from the sending of the request. The client
 *       property {@value #CALL_TIMEOUT_PROPERTY}; no default.</li>
 * </ul>
 *
 * <p>A property is the client's ({@code RestClientBuilder.property}), else the system property of the same name; it is a
 * number of milliseconds, a number given as text included. A value that is no number of zero or more is ignored. The
 * wait for the headers is cut short by the call deadline when that is shorter.</p>
 */
record CyranoTimeouts(long headersMs, long bodyIdleMs, long callMs) {

    /** The property of the wait for the response headers, in milliseconds. */
    static final String HEADERS_TIMEOUT_PROPERTY = "io.vidocq.cyrano.headers-timeout";
    /** The property of the silence between two pieces of the response body, in milliseconds. */
    static final String BODY_IDLE_TIMEOUT_PROPERTY = "io.vidocq.cyrano.body-idle-timeout";
    /** The property of the whole call, in milliseconds. */
    static final String CALL_TIMEOUT_PROPERTY = "io.vidocq.cyrano.call-timeout";

    static final long DEFAULT_HEADERS_MS = 30_000L;
    static final long DEFAULT_BODY_IDLE_MS = 60_000L;

    /** No wait is bounded. */
    static final CyranoTimeouts NONE = new CyranoTimeouts(0, 0, 0);

    /** Both waits of the silence, the headers and the body, bounded by {@code readTimeoutMs}; no call deadline. */
    static CyranoTimeouts silence(long readTimeoutMs) {
        return new CyranoTimeouts(readTimeoutMs, readTimeoutMs, 0);
    }

    static CyranoTimeouts of(CyranoClientConfiguration configuration) {
        long read = configuration.getReadTimeoutMs();
        return new CyranoTimeouts(
                setting(configuration, HEADERS_TIMEOUT_PROPERTY, read >= 0 ? read : DEFAULT_HEADERS_MS),
                setting(configuration, BODY_IDLE_TIMEOUT_PROPERTY, read >= 0 ? read : DEFAULT_BODY_IDLE_MS),
                setting(configuration, CALL_TIMEOUT_PROPERTY, 0));
    }

    /** Whether any wait is bounded. */
    boolean bounded() {
        return headersMs > 0 || bodyIdleMs > 0 || callMs > 0;
    }

    private static long setting(CyranoClientConfiguration configuration, String name, long fallback) {
        Object configured = configuration.getProperty(name);
        if (configured == null) {
            configured = System.getProperty(name);
        }
        long value = -1;
        if (configured instanceof Number number) {
            value = number.longValue();
        } else if (configured != null) {
            try {
                value = Long.parseLong(configured.toString().strip());
            } catch (NumberFormatException _) {
                // Ignored, as a value that is no number of zero or more.
            }
        }
        return value >= 0 ? value : fallback;
    }
}

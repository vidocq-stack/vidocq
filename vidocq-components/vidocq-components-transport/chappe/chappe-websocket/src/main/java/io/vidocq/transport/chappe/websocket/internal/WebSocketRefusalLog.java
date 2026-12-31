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
package io.vidocq.transport.chappe.websocket.internal;

import java.util.function.LongSupplier;

import io.vidocq.transport.chappe.api.internal.LogRation;
import io.vidocq.transport.chappe.api.internal.LogText;

/**
 * The log of a WebSocket handshake the origin policy refused. A client chooses the origin and the path, and may
 * repeat the request at will: the line carries both escaped and cut after {@value #VALUE_MAX} characters, and the
 * WARNING lines are rationed across the JVM, which shares one log: {@value #BURST} at once, then one per second; a
 * refusal past them is at DEBUG only, and the next WARNING line counts those. Thread-safe. Not an API.
 */
public final class WebSocketRefusalLog {

    /** The most characters of the origin, and of the path, a line carries. */
    static final int VALUE_MAX = 256;

    /** The WARNING lines written at once before the ration applies. */
    static final int BURST = LogRation.BURST;

    private static final WebSocketRefusalLog SHARED = new WebSocketRefusalLog(System::nanoTime);

    private final LogRation ration;

    WebSocketRefusalLog(LongSupplier clock) {
        this.ration = new LogRation(clock);
    }

    /**
     * Logs to {@code log} that the handshake from {@code origin} on {@code path} was refused by {@code setting}.
     * {@code detail}, empty or the reason the policy gives from its own configuration (never from the request), is
     * added after the setting.
     */
    public static void refused(System.Logger log, String origin, String path, String setting, String detail) {
        SHARED.write(log, origin, path, setting, detail);
    }

    void write(System.Logger log, String origin, String path, String setting) {
        write(log, origin, path, setting, "");
    }

    void write(System.Logger log, String origin, String path, String setting, String detail) {
        var line = new StringBuilder("WebSocket handshake from origin ");
        LogText.appendEscaped(line, origin == null ? "null" : origin, VALUE_MAX);
        line.append(" refused on ");
        LogText.appendEscaped(line, path == null ? "null" : path, VALUE_MAX);
        line.append(": not the server's origin and not allowed by ")
                .append(setting)
                .append(detail);
        String text = line.toString();
        long skipped = ration.take();
        if (skipped >= 0) {
            log.log(
                    System.Logger.Level.WARNING,
                    skipped == 0 ? text : text + "; " + skipped + " more refusals logged at DEBUG only");
        }
        log.log(System.Logger.Level.DEBUG, text);
    }
}

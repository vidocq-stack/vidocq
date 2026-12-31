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
package io.vidocq.transport.chappe.api.internal;

import java.util.function.LongSupplier;

/**
 * The log of a {@code Takeover} that no protocol of the transport runs, which the transport answers {@code 500}. The
 * route that built it answers it to every request that matches, and a client may repeat the request at will: the line
 * names the type of the takeover and carries the path escaped and cut after {@value #VALUE_MAX} characters, and the
 * WARNING lines are rationed across the JVM, which shares one log: {@value #BURST} at once, then one per second; a
 * refusal past them is at DEBUG only, and the next WARNING line counts those. Thread-safe. Not an API.
 */
public final class TakeoverRefusalLog {

    /** The most characters of the path, and of the type name, a line carries. */
    static final int VALUE_MAX = 256;

    /** The WARNING lines written at once before the ration applies. */
    static final int BURST = LogRation.BURST;

    private static final TakeoverRefusalLog SHARED = new TakeoverRefusalLog(System::nanoTime);

    private final LogRation ration;

    TakeoverRefusalLog(LongSupplier clock) {
        this.ration = new LogRation(clock);
    }

    /**
     * Logs to {@code log} that the response of type {@code type} to the request for {@code path} is a takeover that
     * no protocol of the transport runs, answered {@code 500}.
     */
    public static void unrunnable(System.Logger log, Class<?> type, String path) {
        SHARED.write(log, type, path);
    }

    void write(System.Logger log, Class<?> type, String path) {
        var line = new StringBuilder("The response of type ");
        LogText.appendEscaped(line, type.getName(), VALUE_MAX);
        line.append(" to the request for ");
        LogText.appendEscaped(line, path == null ? "null" : path, VALUE_MAX);
        line.append(" is a Takeover that no protocol of this transport runs; answered 500");
        String text = line.toString();
        long skipped = ration.take();
        if (skipped >= 0) {
            log.log(
                    System.Logger.Level.WARNING,
                    skipped == 0 ? text : text + "; " + skipped + " more logged at DEBUG only");
        }
        log.log(System.Logger.Level.DEBUG, text);
    }
}

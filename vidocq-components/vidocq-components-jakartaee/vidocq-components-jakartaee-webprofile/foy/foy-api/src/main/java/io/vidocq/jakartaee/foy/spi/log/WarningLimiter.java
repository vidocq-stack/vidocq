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
package io.vidocq.jakartaee.foy.spi.log;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Lets one WARNING line per key through every {@link #PERIOD_MILLIS}: a failure a client can repeat at will (one per
 * request) must not flood the server log. The caller logs the others at {@code DEBUG}. The keys are a bounded set
 * the application or the container declares, such as servlet names, never a request value.
 */
public final class WarningLimiter {

    /** The shortest time between two WARNING lines of one key. */
    public static final long PERIOD_MILLIS = 60_000;

    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    private static final class Window {
        private boolean warned;
        private long lastWarning;
        private long suppressed;
    }

    public WarningLimiter() {
        this(() -> System.nanoTime() / 1_000_000);
    }

    /** A limiter reading a monotonic time in milliseconds from {@code clock}; the default is {@code System.nanoTime()}, which a wall-clock step cannot hold back. */
    public WarningLimiter(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Whether a WARNING for {@code key} may be logged now.
     *
     * @return {@code -1} when it must not (the caller logs at {@code DEBUG}); otherwise the number of warnings of
     *         {@code key} held back since the previous one
     */
    public long admit(String key) {
        long now = clock.getAsLong();
        Window window = windows.computeIfAbsent(key == null ? "" : key, _ -> new Window());
        synchronized (window) {
            if (window.warned && now - window.lastWarning < PERIOD_MILLIS) {
                window.suppressed++;
                return -1;
            }
            long suppressed = window.suppressed;
            window.warned = true;
            window.lastWarning = now;
            window.suppressed = 0;
            return suppressed;
        }
    }

    /**
     * Logs the text of {@code message} to {@code log} at WARNING when {@link #admit} lets {@code key} through, saying
     * how many were held back since the previous one; at {@code DEBUG} otherwise. The text is built only when it is
     * logged, and logged as is, never formatted: it may quote request values.
     */
    public void log(System.Logger log, String key, Supplier<String> message) {
        long heldBack = admit(key);
        if (heldBack < 0) {
            if (log.isLoggable(System.Logger.Level.DEBUG)) log.log(System.Logger.Level.DEBUG, message.get());
        } else {
            String text = message.get();
            log.log(System.Logger.Level.WARNING, heldBack == 0 ? text
                    : text + " (" + heldBack + " more since the previous warning, logged at DEBUG)");
        }
    }
}

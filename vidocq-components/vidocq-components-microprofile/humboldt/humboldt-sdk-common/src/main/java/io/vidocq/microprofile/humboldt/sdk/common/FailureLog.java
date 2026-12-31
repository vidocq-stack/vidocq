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
package io.vidocq.microprofile.humboldt.sdk.common;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * Says in the application's log that telemetry is being lost, without filling it: an application that cannot reach its
 * collector fails an export every few seconds, as long as that lasts.
 *
 * <ul>
 *   <li>the first failure is logged at once;</li>
 *   <li>then at most one a minute, with the number of failures since the previous message. It is the rate the
 *       throttled logger of the OpenTelemetry Java SDK settles at;</li>
 *   <li>{@link #recovered} is logged once, after a failure that was logged.</li>
 * </ul>
 *
 * <p>A failure that comes and goes is bounded too: less than a minute after a logged failure, neither the next one nor
 * the recovery from it is logged.</p>
 *
 * <p>The messages are logged under {@link ExportContext}: they are never exported.</p>
 */
public final class FailureLog {

    private static final long INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final Logger logger;
    private final Clock clock;
    /** Whether the last message logged is a failure: read without the lock by every successful export. */
    private volatile boolean failing;
    /** Whether a failure was ever logged, at {@link #loggedAtNanos}; guarded by this, like the two fields below. */
    private boolean logged;
    private long loggedAtNanos;
    private long failuresNotLogged;

    public FailureLog(Logger logger) {
        this(logger, Clock.system());
    }

    /** @param clock what measures the minute between two messages, {@link Clock#nanoTime()} */
    public FailureLog(Logger logger, Clock clock) {
        this.logger = logger;
        this.clock = clock;
    }

    /**
     * Logs the failure as a warning, unless one was logged less than a minute ago.
     *
     * @param message what failed and why; asked for only when it is logged
     */
    public void failed(Supplier<String> message) {
        failed(message, null);
    }

    /**
     * Logs the failure as a warning, unless one was logged less than a minute ago.
     *
     * @param message what failed and why; asked for only when it is logged
     * @param thrown  logged with its stack trace, when not {@code null}
     */
    public void failed(Supplier<String> message, Throwable thrown) {
        long since;
        synchronized (this) {
            long now = clock.nanoTime();
            if (logged && now - loggedAtNanos < INTERVAL_NANOS) {
                failuresNotLogged++;
                return;
            }
            logged = true;
            loggedAtNanos = now;
            since = failuresNotLogged;
            failuresNotLogged = 0;
            failing = true;
        }
        String text = since == 0 ? message.get()
                : message.get() + " (" + since + " other failures since the previous message)";
        ExportContext.run(() -> logger.log(Level.WARNING, text, thrown));
    }

    /**
     * Logs, once, that what failed works again; does nothing when no failure was logged since the last time.
     *
     * @param message asked for only when it is logged
     */
    public void recovered(Supplier<String> message) {
        if (!failing) {
            return;
        }
        synchronized (this) {
            if (!failing) {
                return;
            }
            failing = false;
        }
        ExportContext.run(() -> logger.log(Level.INFO, message.get()));
    }
}

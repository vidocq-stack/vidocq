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
package io.vidocq.chappe.http.internal;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The log of a handler that failed and was answered 500, over HTTP/1.1 and HTTP/2 (BUG-20261213-01). Not an API: the
 * connections of this module share it.
 *
 * <p>A handler may fail on what a client sent, at will and once per request. Its log was a WARNING with the raw path
 * and the stack trace: the path reached the log as the client wrote it, and each request of a few dozen bytes wrote
 * kilobytes. Now the line names the method, the path escaped and cut after {@value #PATH_MAX} characters, and the
 * class of the failure with its message, which may quote the request, escaped the same way and cut after
 * {@value #MESSAGE_MAX} characters. The stack trace goes to DEBUG, with the same line. The WARNING lines are rationed across the JVM, which shares one log: {@value #BURST} at once, then one per
 * second; a failure past them is at DEBUG only, and the next WARNING line counts those. Thread-safe.
 */
public final class HandlerFailureLog {

    /** The most characters of a path a line carries. */
    static final int PATH_MAX = 256;

    /** The most characters of the failure's message a line carries. */
    static final int MESSAGE_MAX = 256;

    /** The WARNING lines written at once before the ration applies. */
    static final int BURST = 10;

    /** The time that earns one more WARNING line, up to {@link #BURST}. */
    private static final long REFILL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final HandlerFailureLog SHARED = new HandlerFailureLog(System::nanoTime);

    private final LongSupplier clock;
    private long allowance = BURST;
    private long refilledAt;
    private long unreported;

    HandlerFailureLog(LongSupplier clock) {
        this.clock = clock;
        this.refilledAt = clock.getAsLong();
    }

    /** Logs to {@code log} that the handler of {@code method} {@code path} failed with {@code failure}. */
    public static void log(System.Logger log, Object method, String path, Throwable failure) {
        SHARED.write(log, String.valueOf(method), path, failure);
    }

    void write(System.Logger log, String method, String path, Throwable failure) {
        var line = new StringBuilder("The handler of ").append(method).append(' ');
        LogText.appendEscaped(line, path == null ? "null" : path, PATH_MAX);
        line.append(" failed (").append(failure.getClass().getName());
        String message = failure.getMessage();
        if (message != null) {
            line.append(": ");
            LogText.appendEscaped(line, message, MESSAGE_MAX);
        }
        line.append("), answered 500");
        String text = line.toString();
        long skipped = take();
        if (skipped >= 0) {
            log.log(
                    System.Logger.Level.WARNING,
                    skipped == 0 ? text : text + "; " + skipped + " more handler failures logged at DEBUG only");
        }
        log.log(System.Logger.Level.DEBUG, text, failure);
    }

    /**
     * Takes one WARNING line from the allowance: the failures logged at DEBUG only since the last one, or {@code -1}
     * when the allowance is spent, and this failure is counted instead.
     */
    private synchronized long take() {
        long now = clock.getAsLong();
        long earned = (now - refilledAt) / REFILL_NANOS;
        if (earned > 0) {
            allowance = Math.min(BURST, allowance + earned);
            refilledAt = allowance == BURST ? now : refilledAt + earned * REFILL_NANOS;
        }
        if (allowance == 0) {
            unreported++;
            return -1;
        }
        allowance--;
        long skipped = unreported;
        unreported = 0;
        return skipped;
    }
}

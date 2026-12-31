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
package io.vidocq.jakartaee.foy.internal.error;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * A copy of a failure that is safe to hand to the server log: the stack trace a log formatter prints through
 * {@link Throwable#printStackTrace()} holds the message of the failure and of each of its causes and suppressed
 * failures, and a message may quote a request value (a number that does not parse, an unknown enum constant). The
 * copy keeps each stack and the chain, and writes the head of each throwable, its class and message, through
 * {@link ControlCharacters#escape(String)}, so one record stays in the lines of its own stack trace.
 */
public final class LoggedFailure extends Throwable {

    private static final long serialVersionUID = 1L;
    /** The deepest chain of causes and suppressed failures that is copied; the rest is left out. */
    private static final int MAX_DEPTH = 32;

    private final String className;

    private LoggedFailure(String className, String message, Throwable cause) {
        super(message, cause);
        this.className = className;
    }

    /** {@code thrown} as a copy safe to log; {@code null} stays {@code null}. */
    public static Throwable of(Throwable thrown) {
        return thrown == null ? null : copy(thrown, new IdentityHashMap<>(), 0);
    }

    private static Throwable copy(Throwable thrown, Map<Throwable, Boolean> seen, int depth) {
        seen.put(thrown, Boolean.TRUE);
        Throwable cause = thrown.getCause();
        Throwable copiedCause = cause == null || seen.containsKey(cause) || depth >= MAX_DEPTH ? null
                : copy(cause, seen, depth + 1);
        var copy = new LoggedFailure(thrown.getClass().getName(), ControlCharacters.escape(thrown.getLocalizedMessage()),
                copiedCause);
        copy.setStackTrace(thrown.getStackTrace());
        for (Throwable suppressed : thrown.getSuppressed()) {
            if (!seen.containsKey(suppressed) && depth < MAX_DEPTH) copy.addSuppressed(copy(suppressed, seen, depth + 1));
        }
        return copy;
    }

    /**
     * The class name of the original failure, then its message. Kept as {@code toString()}: a {@code getMessage()}
     * override would leave the trace head prefixed with this class's own name.
     */
    @Override
    @SuppressWarnings("OverrideThrowableToString")
    public String toString() {
        String message = getLocalizedMessage();
        return message == null ? className : className + ": " + message;
    }
}

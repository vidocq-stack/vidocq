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
package io.vidocq.transport.chappe.http.internal;

/**
 * Walks the causes of a failure that escaped a handler, to tell the client's failure (a request body that could not be
 * read) from the application's, over HTTP/1.1 and HTTP/2 alike (BUG-20261209-120, BUG-20261210-47). At most
 * {@value #MAX_DEPTH} causes deep: a cycle of causes ends there.
 */
public final class Causes {

    private static final int MAX_DEPTH = 16;

    private Causes() {}

    /** Whether {@code failure} or one of its causes is a {@code type}. */
    public static boolean isA(Throwable failure, Class<? extends Throwable> type) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++, t = t.getCause()) {
            if (type.isInstance(t)) return true;
        }
        return false;
    }

    /** Whether {@code failure} or one of its causes is {@code cause} itself, not an equal one; never for a null one. */
    public static boolean holds(Throwable failure, Throwable cause) {
        if (cause == null) return false;
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++, t = t.getCause()) {
            if (t.equals(cause)) return true; // Throwable.equals is identity: the same exception, not an equal one
        }
        return false;
    }
}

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
package io.vidocq.jakartaee.foy.internal.listener;

/**
 * The failures of the listeners told of one event: each listener is called whatever the ones before it threw, and
 * the first {@code RuntimeException} is rethrown once all were told ({@link #rethrow()}), the later ones suppressed
 * in it. An {@code Error} is not caught: it propagates at once, as it always did.
 */
public final class ListenerFailures {

    private RuntimeException first;

    /** Runs {@code call}, keeping its {@code RuntimeException}, if any, for {@link #rethrow()}. */
    public void call(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            if (first == null) {
                first = e;
            } else if (!first.equals(e)) {
                first.addSuppressed(e);
            }
        }
    }

    /** The first failure kept, the later ones suppressed in it; {@code null} for none. */
    public RuntimeException first() {
        return first;
    }

    /** Throws the first failure kept, if any. */
    public void rethrow() {
        if (first != null) {
            throw first;
        }
    }
}

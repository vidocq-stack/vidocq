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
package io.vidocq.huygens.core;

import io.vidocq.huygens.core.internal.ContextCapture;
import io.vidocq.huygens.core.internal.HuygensManagedExecutorService;
import io.vidocq.huygens.core.internal.HuygensManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.List;

/**
 * The assembly API of the Huygens brick: how a container adapter or a Vidocq
 * runtime extension creates the default managed resources, without reaching into
 * the engine's internal package.
 *
 * <p>Each resource discovers the {@code ThreadContextProvider}s of the thread
 * context through {@link java.util.ServiceLoader}, as the spec's default capture
 * requires; a container that assembles its own provider list uses the engine
 * constructors directly (H4, PLAN.md).
 */
public final class Huygens {

    private Huygens() {
    }

    /**
     * The default {@link ManagedExecutorService}: virtual threads, context captured
     * at submission from every discovered {@code ThreadContextProvider}.
     */
    public static ManagedExecutorService defaultManagedExecutorService() {
        return new HuygensManagedExecutorService();
    }

    /**
     * The default {@link ManagedScheduledExecutorService}: same capture semantics,
     * with the scheduling contract of the spec (delays, fixed rate/delay, triggers).
     */
    public static ManagedScheduledExecutorService defaultManagedScheduledExecutorService() {
        return new HuygensManagedScheduledExecutorService();
    }

    /**
     * A {@link ManagedExecutorService} that captures only the given providers, for a
     * container that assembles its own provider list instead of relying on
     * {@link java.util.ServiceLoader} discovery.
     */
    public static ManagedExecutorService defaultManagedExecutorService(List<ThreadContextProvider> providers) {
        return new HuygensManagedExecutorService(ContextCapture.of(providers));
    }

    /**
     * A {@link ManagedScheduledExecutorService} that captures only the given providers,
     * for a container that assembles its own provider list.
     */
    public static ManagedScheduledExecutorService defaultManagedScheduledExecutorService(
            List<ThreadContextProvider> providers) {
        return new HuygensManagedScheduledExecutorService(ContextCapture.of(providers));
    }
}

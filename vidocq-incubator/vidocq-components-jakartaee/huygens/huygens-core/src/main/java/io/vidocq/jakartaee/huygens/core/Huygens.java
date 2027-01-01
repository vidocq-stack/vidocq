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
package io.vidocq.jakartaee.huygens.core;

import io.vidocq.jakartaee.huygens.core.internal.HuygensContextService;
import io.vidocq.jakartaee.huygens.core.internal.HuygensExecutor;
import io.vidocq.jakartaee.huygens.core.internal.HuygensScheduledExecutor;
import io.vidocq.jakartaee.huygens.core.internal.HuygensThreadFactory;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;

/**
 * Entry point of the Huygens brick: the factories of the Jakarta Concurrency
 * objects ({@link ContextService}, {@link ManagedExecutorService},
 * {@link ManagedScheduledExecutorService}, {@link ManagedThreadFactory}), without
 * a container.
 */
public final class Huygens {

    private Huygens() {
    }

    public static ContextService contextService(ContextServiceSettings settings) {
        return new HuygensContextService(settings);
    }

    public static ManagedExecutorService managedExecutorService(String name, ExecutorSettings settings, ContextService context) {
        return new HuygensExecutor(name, settings, context);
    }

    /**
     * Creates the managed scheduled executor service of Huygens: a managed executor
     * service that also schedules one-shot tasks after a delay.
     */
    public static ManagedScheduledExecutorService managedScheduledExecutorService(String name, ExecutorSettings settings,
            ContextService context) {
        return new HuygensScheduledExecutor(name, settings, context);
    }

    public static ManagedThreadFactory managedThreadFactory(String name, ContextService context, int priority, boolean virtual) {
        return new HuygensThreadFactory(name, context, priority, virtual);
    }

    public static void shutdown(ManagedExecutorService executor) {
        if (executor instanceof HuygensExecutor huygens) {
            huygens.shutdownByHuygens();
        } else {
            throw new IllegalArgumentException("Not a Huygens managed executor service: " + executor);
        }
    }

    public static void shutdown(ManagedThreadFactory factory) {
        if (factory instanceof HuygensThreadFactory huygens) {
            huygens.shutdownByHuygens();
        } else {
            throw new IllegalArgumentException("Not a Huygens managed thread factory: " + factory);
        }
    }
}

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
package io.vidocq.jakartaee.huygens.core.internal;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.spi.ContextRunner;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * The thread context captured from one thread to be applied on another: one snapshot
 * per context type that the settings propagate or clear. Running a task in the
 * capture begins the snapshots in order and ends them in reverse order, when the
 * task completes, when it throws, and when a begin throws (the begun ones are ended).
 */
public final class ContextCapture {

    private final List<ThreadContextSnapshot> snapshots;

    private ContextCapture(List<ThreadContextSnapshot> snapshots) {
        this.snapshots = snapshots;
    }

    /**
     * Captures the current thread context of the providers, following the settings:
     * a type named in propagated is captured from this thread, a type named in
     * cleared yields its empty context, a type named in unchanged is left alone, and
     * a type named nowhere else is captured when "Remaining" is propagated.
     */
    public static ContextCapture capture(List<ThreadContextProvider> providers, ContextServiceSettings settings) {
        List<ThreadContextSnapshot> snapshots = new ArrayList<>();
        for (ThreadContextProvider provider : providers) {
            String type = provider.getThreadContextType();
            if (settings.propagated().contains(type)) {
                snapshots.add(provider.currentContext(Map.of()));
            } else if (settings.cleared().contains(type)) {
                snapshots.add(provider.clearedContext(Map.of()));
            } else if (settings.unchanged().contains(type)) {
                // Left alone: the executing thread keeps its own context of this type.
            } else if (settings.propagated().contains(ContextServiceDefinition.ALL_REMAINING)) {
                snapshots.add(provider.currentContext(Map.of()));
            }
        }
        return new ContextCapture(List.copyOf(snapshots));
    }

    /** Runs the task with the capture applied. */
    public void run(Runnable task) {
        List<ThreadContextRestorer> begun = begin();
        try {
            task.run();
        } finally {
            endAll(begun);
        }
    }

    /** Calls the task with the capture applied. */
    public <V> V call(Callable<V> task) throws Exception {
        List<ThreadContextRestorer> begun = begin();
        try {
            return task.call();
        } finally {
            endAll(begun);
        }
    }

    /** Gets from the task with the capture applied. */
    public <V> V get(Supplier<V> task) {
        List<ThreadContextRestorer> begun = begin();
        try {
            return task.get();
        } finally {
            endAll(begun);
        }
    }

    /**
     * The capture as a {@link ContextRunner}: {@link ContextRunner#enter()} begins
     * every snapshot and the returned scope ends them, for the generated
     * contextual proxies and the reflective fallback.
     */
    public ContextRunner runner() {
        return () -> {
            List<ThreadContextRestorer> begun = begin();
            return () -> endAll(begun);
        };
    }

    /** Begins every snapshot; a begin that throws ends the ones already begun. */
    private List<ThreadContextRestorer> begin() {
        List<ThreadContextRestorer> begun = new ArrayList<>(snapshots.size());
        try {
            for (ThreadContextSnapshot snapshot : snapshots) {
                begun.add(snapshot.begin());
            }
            return begun;
        } catch (RuntimeException | Error e) {
            endAll(begun);
            throw e;
        }
    }

    /** Ends the begun contexts in reverse order. */
    private static void endAll(List<ThreadContextRestorer> begun) {
        RuntimeException failure = null;
        for (int i = begun.size() - 1; i >= 0; i--) {
            try {
                begun.get(i).endContext();
            } catch (RuntimeException e) {
                // The other contexts are still restored: the thread goes back to its pool clean.
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}

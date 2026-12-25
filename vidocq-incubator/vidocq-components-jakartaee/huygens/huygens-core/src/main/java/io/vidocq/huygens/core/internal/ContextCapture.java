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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * H2 (PLAN.md): the thread context capture/propagation machinery, built on the spec's
 * own SPI {@code jakarta.enterprise.concurrent.spi}. Providers are discovered through
 * {@link ServiceLoader} ({@code META-INF/services/jakarta.enterprise.concurrent.spi.ThreadContextProvider}),
 * as the spec javadoc of {@link ThreadContextProvider} requires.
 *
 * <p>Capture happens on the submitting thread ({@link #capture()}); the captured
 * context is applied on the execution thread with {@link CapturedContext#begin()} and
 * removed with {@link Restorer#end()} — restorers are ended in reverse order, exactly
 * once each, as the SPI contract demands.
 */
public final class ContextCapture {

    private final List<ThreadContextProvider> providers;

    private ContextCapture(List<ThreadContextProvider> providers) {
        // Spec: "It is an error for multiple thread context providers of an identical
        // type to be simultaneously available."
        Set<String> types = new HashSet<>();
        for (ThreadContextProvider provider : providers) {
            if (!types.add(provider.getThreadContextType())) {
                throw new IllegalStateException(
                        "two ThreadContextProviders of the same type '" + provider.getThreadContextType() + "'");
            }
        }
        this.providers = List.copyOf(providers);
    }

    /** Discovers the available providers through {@link ServiceLoader}. */
    public static ContextCapture discover() {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return new ContextCapture(providers);
    }

    /**
     * Explicit provider list — for tests, and for containers that assemble their own
     * providers instead of relying on {@link ServiceLoader} discovery.
     */
    public static ContextCapture of(List<ThreadContextProvider> providers) {
        return new ContextCapture(providers);
    }

    /** The identifiers of the discovered providers. */
    public List<String> providerTypes() {
        return providers.stream().map(ThreadContextProvider::getThreadContextType).toList();
    }

    /**
     * Captures the current thread's context. Must be called on the submitting thread.
     */
    public CapturedContext capture() {
        return capture(Map.of());
    }

    /**
     * Captures the current thread's context with the given execution properties, passed
     * to each provider's {@code currentContext(props)} — contextual proxies created with
     * properties (PLAN.md H2).
     */
    public CapturedContext capture(Map<String, String> props) {
        return capture(props, Map.of());
    }

    /**
     * Captures with a per-type treatment (PLAN.md H4, {@code @ContextServiceDefinition}):
     * a provider mapped to CLEARED snapshots its cleared context, one mapped to
     * UNCHANGED is skipped, anything else — including unmapped types — is propagated.
     */
    public CapturedContext capture(Map<String, String> props, Map<String, ContextTreatment> treatments) {
        List<ThreadContextSnapshot> snapshots = new ArrayList<>(providers.size());
        for (ThreadContextProvider provider : providers) {
            switch (treatments.getOrDefault(provider.getThreadContextType(), ContextTreatment.PROPAGATED)) {
                case PROPAGATED -> snapshots.add(provider.currentContext(props));
                case CLEARED -> snapshots.add(provider.clearedContext(props));
                case UNCHANGED -> {
                    // skipped: the execution thread keeps its own context of this type
                }
            }
        }
        return new CapturedContext(snapshots);
    }

    /** A context captured on one thread, applicable on another. */
    public record CapturedContext(List<ThreadContextSnapshot> snapshots) {

        public CapturedContext {
            snapshots = List.copyOf(snapshots);
        }

        /** Applies the captured context on the current thread; returns its restorer. */
        public Restorer begin() {
            List<ThreadContextRestorer> restorers = new ArrayList<>(snapshots.size());
            for (ThreadContextSnapshot snapshot : snapshots) {
                restorers.add(snapshot.begin());
            }
            return new Restorer(restorers);
        }
    }

    /** Undoes a {@link CapturedContext#begin()}, in reverse order, exactly once each. */
    public record Restorer(List<ThreadContextRestorer> restorers) implements ThreadContextRestorer {

        public Restorer {
            restorers = List.copyOf(restorers);
        }

        @Override
        public void endContext() {
            for (int i = restorers.size() - 1; i >= 0; i--) {
                restorers.get(i).endContext();
            }
        }
    }
}

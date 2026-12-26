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
import io.vidocq.huygens.core.internal.ContextTreatment;
import io.vidocq.huygens.core.internal.ContextTreatments;
import io.vidocq.huygens.core.internal.HuygensContextService;
import io.vidocq.huygens.core.internal.HuygensManagedExecutorService;
import io.vidocq.huygens.core.internal.HuygensManagedScheduledExecutorService;
import io.vidocq.huygens.core.internal.HuygensManagedThreadFactory;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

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
     * The tuning attributes of a {@code @ManagedExecutorDefinition} /
     * {@code @ManagedScheduledExecutorDefinition}: {@code maxAsync} bounds the number of
     * tasks running concurrently ({@code -1}: unbounded, the annotation default), and
     * {@code hungTaskThresholdMillis} is the delay after which a still-running task is
     * reported as hung ({@code -1}: no report, the annotation default).
     */
    public record Tuning(int maxAsync, long hungTaskThresholdMillis) {

        /** The annotation defaults: unbounded concurrency, no hung-task report. */
        public static final Tuning NONE = new Tuning(-1, -1);

        public Tuning {
            if (maxAsync == 0 || maxAsync < -1) {
                throw new IllegalArgumentException("maxAsync must be -1 (unbounded) or positive: " + maxAsync);
            }
            if (hungTaskThresholdMillis == 0 || hungTaskThresholdMillis < -1) {
                throw new IllegalArgumentException(
                        "hungTaskThreshold must be -1 (no report) or positive: " + hungTaskThresholdMillis);
            }
        }
    }

    /**
     * The default {@link ManagedExecutorService}: virtual threads, context captured
     * at submission from every discovered {@code ThreadContextProvider}, with the
     * spec-default treatments of {@code @ContextServiceDefinition} — the Transaction
     * context is {@code cleared}, every other type is propagated.
     */
    public static ManagedExecutorService defaultManagedExecutorService() {
        return defaultManagedExecutorService(discoverProviders());
    }

    /**
     * The default {@link ManagedScheduledExecutorService}: same capture semantics,
     * with the scheduling contract of the spec (delays, fixed rate/delay, triggers).
     */
    public static ManagedScheduledExecutorService defaultManagedScheduledExecutorService() {
        return defaultManagedScheduledExecutorService(discoverProviders());
    }

    /**
     * A {@link ManagedExecutorService} that captures only the given providers, for a
     * container that assembles its own provider list instead of relying on
     * {@link java.util.ServiceLoader} discovery. The spec-default treatments apply:
     * Transaction cleared, every other type propagated.
     */
    public static ManagedExecutorService defaultManagedExecutorService(List<ThreadContextProvider> providers) {
        return new HuygensManagedExecutorService(ContextCapture.of(providers), specDefaultTreatments(providers));
    }

    /**
     * A {@link ManagedScheduledExecutorService} that captures only the given providers,
     * for a container that assembles its own provider list. The spec-default treatments
     * apply: Transaction cleared, every other type propagated.
     */
    public static ManagedScheduledExecutorService defaultManagedScheduledExecutorService(
            List<ThreadContextProvider> providers) {
        return new HuygensManagedScheduledExecutorService(ContextCapture.of(providers), specDefaultTreatments(providers));
    }

    /**
     * The default {@link ManagedThreadFactory}: platform threads (the spec default,
     * {@code @ManagedThreadFactoryDefinition(virtual = false)}; D4 revised 2026-12-25 — the
     * Concurrency TCK probes {@code ManageableThread.isShutdown()} by running the returned
     * thread's target directly, which a virtual thread never does), each task running with
     * the context of the thread that created the factory (spec javadoc). Platform threads
     * implement {@code ManageableThread}.
     */
    public static ManagedThreadFactory defaultManagedThreadFactory() {
        return defaultManagedThreadFactory(discoverProviders());
    }

    /**
     * A {@link ManagedThreadFactory} that captures only the given providers, for a
     * container that assembles its own provider list. The spec-default treatments
     * apply: Transaction cleared, every other type propagated.
     */
    public static ManagedThreadFactory defaultManagedThreadFactory(List<ThreadContextProvider> providers) {
        return new HuygensManagedThreadFactory(ContextCapture.of(providers), specDefaultTreatments(providers),
                false, Thread.NORM_PRIORITY);
    }

    /** The providers discovered through {@link ServiceLoader}. */
    private static List<ThreadContextProvider> discoverProviders() {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return providers;
    }

    /**
     * The spec-default treatments of {@code @ContextServiceDefinition}: {@code cleared}
     * defaults to {TRANSACTION}, {@code propagated} to {ALL_REMAINING} and
     * {@code unchanged} to {} — the Transaction context is cleared, every other
     * context type is propagated.
     */
    private static Map<String, ContextTreatment> specDefaultTreatments(List<ThreadContextProvider> providers) {
        return ContextTreatments.resolve(providers,
                Set.of(jakarta.enterprise.concurrent.ContextServiceDefinition.ALL_REMAINING),
                Set.of(jakarta.enterprise.concurrent.ContextServiceDefinition.TRANSACTION),
                Set.of());
    }

    /**
     * A {@link ManagedThreadFactory} with the given mode, for a
     * {@code @ManagedThreadFactoryDefinition} (H5): {@code virtual} selects virtual
     * threads, otherwise platform threads implementing {@code ManageableThread} with
     * the given priority. The context is captured on the creating thread.
     */
    public static ManagedThreadFactory managedThreadFactory(boolean virtual, int priority) {
        return new HuygensManagedThreadFactory(ContextCapture.discover(), virtual, priority);
    }

    /**
     * A {@link ManagedThreadFactory} with the given mode over an explicit provider list.
     */
    public static ManagedThreadFactory managedThreadFactory(List<ThreadContextProvider> providers,
            boolean virtual, int priority) {
        return new HuygensManagedThreadFactory(ContextCapture.of(providers), virtual, priority);
    }

    /**
     * Marks the threads of a factory created by this facade for shutdown — the job of the
     * CDI disposer, the spec interface carrying no lifecycle method.
     */
    public static void shutdownManagedThreadFactory(ManagedThreadFactory factory) {
        if (factory instanceof HuygensManagedThreadFactory huygens) {
            huygens.shutdown();
        }
    }

    /**
     * Shuts a managed executor created by this facade down — the job of the CDI disposer,
     * the application-facing lifecycle methods throwing {@link IllegalStateException}
     * (Jakarta Concurrency 3.1, provider requirements). A
     * {@link ManagedScheduledExecutorService} is also a {@link ManagedExecutorService}:
     * both Huygens types are recognized.
     */
    public static void shutdownManagedExecutorService(ManagedExecutorService executor) {
        if (executor instanceof HuygensManagedScheduledExecutorService scheduled) {
            scheduled.shutdownContainer();
        } else if (executor instanceof HuygensManagedExecutorService huygens) {
            huygens.shutdownContainer();
        }
    }

    /**
     * Shuts a managed scheduled executor created by this facade down — the job of the CDI
     * disposer, the application-facing lifecycle methods throwing
     * {@link IllegalStateException} (Jakarta Concurrency 3.1, provider requirements).
     */
    public static void shutdownManagedScheduledExecutorService(ManagedScheduledExecutorService executor) {
        if (executor instanceof HuygensManagedScheduledExecutorService scheduled) {
            scheduled.shutdownContainer();
        }
    }

    /**
     * A {@link ContextService} whose captures honor the {@code propagated}/{@code cleared}/{@code unchanged}
     * lists of a {@code @ContextServiceDefinition} (PLAN.md H4), over the providers
     * discovered through {@link ServiceLoader}. The lists hold context type names;
     * {@code ContextServiceDefinition.ALL_REMAINING} stands for every type not
     * explicitly listed.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ContextService defaultContextService(Set<String> propagated, Set<String> cleared,
            Set<String> unchanged) {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return defaultContextService(providers, propagated, cleared, unchanged);
    }

    /**
     * A {@link ContextService} with the given treatments, over an explicit provider
     * list — for a container that assembles its own providers.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ContextService defaultContextService(List<ThreadContextProvider> providers,
            Set<String> propagated, Set<String> cleared, Set<String> unchanged) {
        Map<String, ContextTreatment> treatments = ContextTreatments.resolve(providers, propagated, cleared, unchanged);
        ContextCapture capture = ContextCapture.of(providers);
        return new HuygensContextService(new HuygensManagedExecutorService(capture), capture, treatments);
    }

    // --- resources of a definition whose context attribute names a ContextService ---

    /**
     * A {@link ManagedExecutorService} whose tasks capture with the per-type treatments
     * of a {@code @ContextServiceDefinition} (PLAN.md point 2): the {@code context}
     * attribute of a {@code @ManagedExecutorDefinition} names the context service whose
     * {@code propagated}/{@code cleared}/{@code unchanged} lists apply. The providers
     * are discovered through {@link ServiceLoader}.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedExecutorService managedExecutorService(Set<String> propagated, Set<String> cleared,
            Set<String> unchanged) {
        return managedExecutorService(propagated, cleared, unchanged, Tuning.NONE);
    }

    /**
     * A {@link ManagedExecutorService} with the given treatments and tuning, over the
     * providers discovered through {@link ServiceLoader}.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedExecutorService managedExecutorService(Set<String> propagated, Set<String> cleared,
            Set<String> unchanged, Tuning tuning) {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return managedExecutorService(providers, propagated, cleared, unchanged, tuning);
    }

    /**
     * A {@link ManagedExecutorService} with the given treatments over an explicit
     * provider list — for a container that assembles its own providers.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedExecutorService managedExecutorService(List<ThreadContextProvider> providers,
            Set<String> propagated, Set<String> cleared, Set<String> unchanged) {
        return managedExecutorService(providers, propagated, cleared, unchanged, Tuning.NONE);
    }

    /**
     * A {@link ManagedExecutorService} with the given treatments and tuning over an
     * explicit provider list — for a container that assembles its own providers.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedExecutorService managedExecutorService(List<ThreadContextProvider> providers,
            Set<String> propagated, Set<String> cleared, Set<String> unchanged, Tuning tuning) {
        return new HuygensManagedExecutorService(ContextCapture.of(providers),
                ContextTreatments.resolve(providers, propagated, cleared, unchanged), tuning);
    }

    /**
     * A {@link ManagedScheduledExecutorService} whose tasks capture with the per-type
     * treatments of a {@code @ContextServiceDefinition} (PLAN.md point 2), over the
     * providers discovered through {@link ServiceLoader}.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedScheduledExecutorService managedScheduledExecutorService(Set<String> propagated,
            Set<String> cleared, Set<String> unchanged) {
        return managedScheduledExecutorService(propagated, cleared, unchanged, Tuning.NONE);
    }

    /**
     * A {@link ManagedScheduledExecutorService} with the given treatments and tuning,
     * over the providers discovered through {@link ServiceLoader}.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedScheduledExecutorService managedScheduledExecutorService(Set<String> propagated,
            Set<String> cleared, Set<String> unchanged, Tuning tuning) {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return managedScheduledExecutorService(providers, propagated, cleared, unchanged, tuning);
    }

    /**
     * A {@link ManagedScheduledExecutorService} with the given treatments over an
     * explicit provider list.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedScheduledExecutorService managedScheduledExecutorService(
            List<ThreadContextProvider> providers, Set<String> propagated, Set<String> cleared,
            Set<String> unchanged) {
        return managedScheduledExecutorService(providers, propagated, cleared, unchanged, Tuning.NONE);
    }

    /**
     * A {@link ManagedScheduledExecutorService} with the given treatments and tuning over
     * an explicit provider list.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedScheduledExecutorService managedScheduledExecutorService(
            List<ThreadContextProvider> providers, Set<String> propagated, Set<String> cleared,
            Set<String> unchanged, Tuning tuning) {
        return new HuygensManagedScheduledExecutorService(ContextCapture.of(providers),
                ContextTreatments.resolve(providers, propagated, cleared, unchanged), tuning);
    }

    /**
     * A {@link ManagedThreadFactory} whose single capture honors the per-type treatments
     * of a {@code @ContextServiceDefinition} (PLAN.md point 2), over the providers
     * discovered through {@link ServiceLoader}.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedThreadFactory managedThreadFactory(Set<String> propagated, Set<String> cleared,
            Set<String> unchanged, boolean virtual, int priority) {
        List<ThreadContextProvider> providers = new ArrayList<>();
        ServiceLoader.load(ThreadContextProvider.class).forEach(providers::add);
        return managedThreadFactory(providers, propagated, cleared, unchanged, virtual, priority);
    }

    /**
     * A {@link ManagedThreadFactory} with the given treatments over an explicit provider
     * list.
     *
     * @throws IllegalArgumentException when a context type appears in several lists
     */
    public static ManagedThreadFactory managedThreadFactory(List<ThreadContextProvider> providers,
            Set<String> propagated, Set<String> cleared, Set<String> unchanged, boolean virtual, int priority) {
        return new HuygensManagedThreadFactory(ContextCapture.of(providers),
                ContextTreatments.resolve(providers, propagated, cleared, unchanged), virtual, priority);
    }
}

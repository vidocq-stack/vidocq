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

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Point 2 (PLAN.md): a managed executor, scheduled executor or thread factory created
 * for a definition whose {@code context} attribute names a {@code @ContextServiceDefinition}
 * captures with that definition's per-type treatments — a cleared provider applies its
 * cleared context, an unchanged one is skipped, the rest is propagated. The default
 * reference ({@code java:comp/DefaultContextService}) keeps the all-propagated capture
 * of the default resources.
 */
class ManagedResourceTreatmentsTest {

    private static final String TYPE = RecordingThreadContextProvider.TYPE;
    private static final String REMAINING = ContextServiceDefinition.ALL_REMAINING;

    private static RecordingThreadContextProvider provider(List<String> events) {
        return new RecordingThreadContextProvider(TYPE, events);
    }

    @Test
    void anExecutorClearsTheProvidersItsContextReferenceClears() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        var executor = Huygens.managedExecutorService(List.of(provider), Set.of(), Set.of(TYPE), Set.of());
        try {
            provider.state.set("secret");
            var seen = new AtomicReference<>("unset");
            executor.submit(() -> seen.set(provider.state.get())).get(5, TimeUnit.SECONDS);

            assertNull(seen.get(), "the task runs under the cleared context");
            assertEquals("secret", provider.state.get(), "the submitting thread keeps its own context");
            assertTrue(events.stream().noneMatch(e -> e.startsWith("capture=")),
                    "currentContext was not called: the cleared snapshot was taken instead");
        } finally {
            executor.close();
        }
    }

    @Test
    void anExecutorSkipsTheProvidersItsContextReferenceLeavesUnchanged() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        var executor = Huygens.managedExecutorService(List.of(provider), Set.of(), Set.of(), Set.of(TYPE));
        try {
            provider.state.set("secret");
            var seen = new AtomicReference<>("unset");
            executor.submit(() -> seen.set(provider.state.get())).get(5, TimeUnit.SECONDS);

            assertNull(seen.get(), "nothing was applied: the execution thread keeps its own (empty) state");
            assertTrue(events.isEmpty(), "no snapshot was taken for an unchanged provider");
        } finally {
            executor.close();
        }
    }

    @Test
    void anExecutorWithTheDefaultContextReferencePropagatesEverything() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        var executor = Huygens.managedExecutorService(List.of(provider), Set.of(REMAINING), Set.of(), Set.of());
        try {
            provider.state.set("secret");
            var seen = new AtomicReference<>("unset");
            executor.submit(() -> seen.set(provider.state.get())).get(5, TimeUnit.SECONDS);

            assertEquals("secret", seen.get(), "the default reference propagates every context type");
        } finally {
            executor.close();
        }
    }

    @Test
    void aScheduledExecutorHonorsTheTreatmentsOfItsContextReference() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        var executor = Huygens.managedScheduledExecutorService(List.of(provider), Set.of(), Set.of(TYPE), Set.of());
        try {
            provider.state.set("secret");
            var seen = new AtomicReference<>("unset");
            executor.schedule(() -> seen.set(provider.state.get()), 0, TimeUnit.MILLISECONDS)
                    .get(5, TimeUnit.SECONDS);

            assertNull(seen.get(), "the scheduled task runs under the cleared context");
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(executor);
        }
    }

    @Test
    void aThreadFactoryCapturesWithTheTreatmentsOfItsContextReference() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        provider.state.set("secret");
        var factory = Huygens.managedThreadFactory(List.of(provider), Set.of(), Set.of(TYPE), Set.of(),
                true, Thread.NORM_PRIORITY);
        try {
            var seen = new AtomicReference<>("unset");
            Thread thread = factory.newThread(() -> seen.set(provider.state.get()));
            thread.start();
            thread.join(TimeUnit.SECONDS.toMillis(5));

            assertNull(seen.get(), "the thread runs under the context captured with the cleared treatment");
        } finally {
            Huygens.shutdownManagedThreadFactory(factory);
        }
    }

    @Test
    void aThreadFactoryWithTheDefaultContextReferencePropagatesEverything() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        provider.state.set("secret");
        var factory = Huygens.managedThreadFactory(List.of(provider), Set.of(REMAINING), Set.of(), Set.of(),
                true, Thread.NORM_PRIORITY);
        try {
            var seen = new AtomicReference<>("unset");
            Thread thread = factory.newThread(() -> seen.set(provider.state.get()));
            thread.start();
            thread.join(TimeUnit.SECONDS.toMillis(5));

            assertEquals("secret", seen.get(), "the default reference propagates every context type");
        } finally {
            Huygens.shutdownManagedThreadFactory(factory);
        }
    }

    @Test
    void theDiscoveryVariantsStillWorkWithoutAnyVisibleProvider() throws Exception {
        // In this patched-module test runtime the ServiceLoader sees no provider: the
        // discovery variants must still build usable resources over an empty capture.
        var executor = Huygens.managedExecutorService(Set.of(REMAINING), Set.of(), Set.of());
        try {
            assertEquals("ran", executor.submit(() -> "ran").get(5, TimeUnit.SECONDS));
        } finally {
            executor.close();
        }
        var scheduled = Huygens.managedScheduledExecutorService(Set.of(REMAINING), Set.of(), Set.of());
        try {
            assertEquals("ran", scheduled.schedule(() -> "ran", 0, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(scheduled);
        }
        var factory = Huygens.managedThreadFactory(Set.of(REMAINING), Set.of(), Set.of(), true, Thread.NORM_PRIORITY);
        try {
            var seen = new AtomicReference<>("unset");
            Thread thread = factory.newThread(() -> seen.set("ran"));
            thread.start();
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertEquals("ran", seen.get());
        } finally {
            Huygens.shutdownManagedThreadFactory(factory);
        }
    }

    @Test
    void aContextTypeInSeveralListsIsRefused() {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        var providers = List.<ThreadContextProvider>of(provider);
        var propagated = Set.of(TYPE);
        var cleared = Set.of(TYPE);
        var unchanged = Set.<String>of();
        assertThrows(IllegalArgumentException.class,
                () -> Huygens.managedExecutorService(providers, propagated, cleared, unchanged));
    }
}

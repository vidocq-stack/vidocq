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
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): the per-type context treatments behind
 * {@code @ContextServiceDefinition}'s propagated/cleared/unchanged — a provider
 * mapped to CLEARED applies its cleared context on the execution thread, one
 * mapped to UNCHANGED is skipped, anything else is propagated.
 */
class ContextTreatmentTest {

    private static final String TYPE = RecordingThreadContextProvider.TYPE;

    private static RecordingThreadContextProvider provider(List<String> events) {
        return new RecordingThreadContextProvider(TYPE, events);
    }

    @Test
    void a_cleared_provider_applies_its_cleared_context_on_the_execution_thread() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        ContextCapture capture = ContextCapture.of(List.of(provider));
        provider.state.set("secret");

        ContextCapture.CapturedContext captured =
                capture.capture(Map.of(), Map.of(TYPE, ContextTreatment.CLEARED));

        AtomicReference<String> seen = new AtomicReference<>("unset");
        provider.state.set("other");
        Thread thread = Thread.ofVirtual().start(() -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                seen.set(provider.state.get());
            } finally {
                restorer.endContext();
            }
        });
        thread.join(TimeUnit.SECONDS.toMillis(5));

        assertNull(seen.get(), "the cleared context leaves no state on the execution thread");
        assertEquals("other", provider.state.get(), "the previous state is restored afterwards");
        assertTrue(events.stream().noneMatch(e -> e.startsWith("capture=")),
                "currentContext was not called: the cleared snapshot was taken instead");
    }

    @Test
    void an_unchanged_provider_is_skipped() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        ContextCapture capture = ContextCapture.of(List.of(provider));
        provider.state.set("secret");

        ContextCapture.CapturedContext captured =
                capture.capture(Map.of(), Map.of(TYPE, ContextTreatment.UNCHANGED));

        AtomicReference<String> seen = new AtomicReference<>("unset");
        Thread thread = Thread.ofVirtual().start(() -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                seen.set(provider.state.get());
            } finally {
                restorer.endContext();
            }
        });
        thread.join(TimeUnit.SECONDS.toMillis(5));

        assertNull(seen.get(), "nothing was applied: the execution thread keeps its own (empty) state");
        assertTrue(events.isEmpty(), "no snapshot was taken for an unchanged provider");
    }

    @Test
    void an_unmapped_provider_is_still_propagated() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        ContextCapture capture = ContextCapture.of(List.of(provider));
        provider.state.set("secret");

        ContextCapture.CapturedContext captured = capture.capture(Map.of(), Map.of());

        AtomicReference<String> seen = new AtomicReference<>("unset");
        Thread thread = Thread.ofVirtual().start(() -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                seen.set(provider.state.get());
            } finally {
                restorer.endContext();
            }
        });
        thread.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals("secret", seen.get(), "backward compatibility: unmapped means propagated");
    }

    @Test
    void a_type_in_several_lists_is_refused() {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);

        List<ThreadContextProvider> providers = List.of(provider);
        Set<String> propagated = Set.of(TYPE);
        Set<String> cleared = Set.of(TYPE);
        Set<String> unchanged = Set.of();
        assertThrows(IllegalArgumentException.class,
                () -> ContextTreatments.resolve(providers, propagated, cleared, unchanged),
                "overlap of the same context type across the lists is an error (spec javadoc)");
    }

    @Test
    void remaining_is_implicitly_appended_to_cleared_when_absent_from_every_list() {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);

        Map<String, ContextTreatment> treatments =
                ContextTreatments.resolve(List.of(provider), Set.of(), Set.of(), Set.of());

        assertEquals(ContextTreatment.CLEARED, treatments.get(TYPE),
                "no list mentions Remaining: it is implicitly appended to cleared (spec javadoc)");
    }

    @Test
    void explicit_lists_win_over_remaining() {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        RecordingThreadContextProvider other = new RecordingThreadContextProvider("Other", events);

        Map<String, ContextTreatment> treatments = ContextTreatments.resolve(
                List.of(provider, other), Set.of(ContextServiceDefinition.ALL_REMAINING), Set.of(TYPE), Set.of());

        assertEquals(ContextTreatment.CLEARED, treatments.get(TYPE), "explicit cleared wins");
        assertEquals(ContextTreatment.PROPAGATED, treatments.get("Other"), "Remaining in propagated covers the rest");
    }

    @Test
    void a_context_service_built_with_treatments_honors_them() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingThreadContextProvider provider = provider(events);
        provider.state.set("secret");

        ContextService contextService = Huygens.defaultContextService(
                List.of(provider), Set.of(), Set.of(TYPE), Set.of());

        AtomicReference<String> seen = new AtomicReference<>("unset");
        CountDownLatch ran = new CountDownLatch(1);
        Runnable contextual = contextService.contextualRunnable(() -> {
            seen.set(provider.state.get());
            ran.countDown();
        });
        Thread thread = Thread.ofVirtual().start(contextual);
        thread.join(TimeUnit.SECONDS.toMillis(5));

        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertNull(seen.get(), "the definition's cleared list applies to the contextual action");
    }
}

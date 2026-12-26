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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The {@link Huygens} facade: every factory method assembles a working service. */
class HuygensFacadeTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void defaultManagedExecutorServiceRunsTasks() throws Exception {
        try (var executor = Huygens.defaultManagedExecutorService()) {
            assertEquals("ok", executor.submit(() -> "ok").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void defaultManagedScheduledExecutorServiceSchedulesTasks() throws Exception {
        var executor = Huygens.defaultManagedScheduledExecutorService();
        try {
            assertEquals("ok", executor.schedule(() -> "ok", 10, TimeUnit.MILLISECONDS)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(executor);
        }
    }

    @Test
    void defaultManagedExecutorServiceWithExplicitProvidersPropagatesTheContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = Huygens.defaultManagedExecutorService(List.of(provider))) {
            provider.state.set("alice");
            assertEquals("alice", executor.submit(provider.state::get).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void defaultManagedScheduledExecutorServiceWithExplicitProvidersPropagatesTheContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var executor = Huygens.defaultManagedScheduledExecutorService(List.of(provider));
        try {
            provider.state.set("alice");
            assertEquals("alice", executor.schedule(provider.state::get, 10, TimeUnit.MILLISECONDS)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(executor);
        }
    }

    @Test
    void defaultContextServicePropagatesTheListedTypes() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var service = Huygens.defaultContextService(List.of(provider),
                Set.of(RecordingThreadContextProvider.TYPE), Set.of(), Set.of());
        provider.state.set("alice");
        assertEquals("alice", service.contextualCallable(provider.state::get).call());
        assertEquals("alice", provider.state.get(), "the calling thread is left untouched");
    }

    @Test
    void defaultContextServiceClearsTheListedTypes() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var service = Huygens.defaultContextService(List.of(provider),
                Set.of(), Set.of(RecordingThreadContextProvider.TYPE), Set.of());
        provider.state.set("alice");
        assertNull(service.contextualCallable(provider.state::get).call(),
                "a cleared context is not visible inside the task");
        assertEquals("alice", provider.state.get(), "the calling thread is left untouched");
    }

    @Test
    void defaultContextServiceAppliesRemainingToUnlistedTypes() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var service = Huygens.defaultContextService(List.of(provider),
                Set.of(ContextServiceDefinition.ALL_REMAINING), Set.of(), Set.of());
        provider.state.set("alice");
        assertEquals("alice", service.contextualCallable(provider.state::get).call(),
                "Remaining in propagated covers every unlisted type");
    }

    @Test
    void defaultContextServiceWithDiscoveredProvidersStillWorks() throws Exception {
        // no provider is visible to ServiceLoader in this test runtime: the capture is empty
        var service = Huygens.defaultContextService(Set.of(), Set.of(), Set.of());
        assertEquals("ok", service.contextualCallable(() -> "ok").call());
    }
}

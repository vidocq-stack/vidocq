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
package io.vidocq.huygens.security;

import io.vidocq.huygens.core.Huygens;
import io.vidocq.kerckhoffs.api.CallerContext;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.security.Principal;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H6 (PLAN.md) end to end: the provider discovered through {@link java.util.ServiceLoader}
 * captures the caller of the submitting thread — the bound overlay, else the
 * registered fallback — and binds it on the execution thread; the cleared context
 * runs the task unauthenticated.
 */
class SecurityPropagationTest {

    private record Named(String name) implements Principal {
        @Override
        public String getName() {
            return name;
        }
    }

    @AfterEach
    void resetFallback() {
        CallerContext.fallback(Optional::empty);
    }

    @Test
    void theProviderTypeIsTheSpecConstant() {
        assertEquals("Security", new SecurityThreadContextProvider().getThreadContextType());
        assertEquals(jakarta.enterprise.concurrent.ContextServiceDefinition.SECURITY,
                SecurityThreadContextProvider.TYPE);
    }

    @Test
    void aTaskRunsAsTheSubmittersCallerAndTheSubmitterKeepsIt() throws Exception {
        Principal caller = new Named("alice");
        CallerContext.Restorer binding = CallerContext.bind(Optional.of(caller));
        ManagedExecutorService executor = Huygens.defaultManagedExecutorService();
        try {
            var seen = new AtomicReference<Optional<Principal>>();
            executor.submit(() -> {
                seen.set(CallerContext.currentCaller());
                return null;
            }).get(5, TimeUnit.SECONDS);

            assertEquals(Optional.of(caller), seen.get(), "the task ran as the submitter's caller");
            assertEquals(Optional.of(caller), CallerContext.currentCaller(),
                    "the submitting thread kept its own binding");
        } finally {
            executor.close();
            binding.endContext();
        }
    }

    @Test
    void theFallbackCallerIsCapturedOnARequestThread() throws Exception {
        Principal caller = new Named("alice");
        CallerContext.fallback(() -> Optional.of(caller));
        ManagedExecutorService executor = Huygens.defaultManagedExecutorService();
        try {
            var seen = new AtomicReference<Optional<Principal>>();
            executor.submit(() -> {
                seen.set(CallerContext.currentCaller());
                return null;
            }).get(5, TimeUnit.SECONDS);

            assertEquals(Optional.of(caller), seen.get(), "the request-derived caller propagated");
        } finally {
            executor.close();
        }
    }

    @Test
    void aClearedContextRunsTheTaskUnauthenticated() throws Exception {
        Principal caller = new Named("alice");
        CallerContext.Restorer binding = CallerContext.bind(Optional.of(caller));
        try {
            ContextService service = Huygens.defaultContextService(Set.of(),
                    Set.of(SecurityThreadContextProvider.TYPE), Set.of());
            var seen = new AtomicReference<Optional<Principal>>();
            Thread thread = Thread.ofVirtual().start(() -> service.contextualRunnable(() ->
                    seen.set(CallerContext.currentCaller())).run());
            thread.join(TimeUnit.SECONDS.toMillis(5));

            assertTrue(seen.get().isEmpty(), "the cleared context runs the task unauthenticated");
            assertEquals(Optional.of(caller), CallerContext.currentCaller(),
                    "the submitting thread kept its own binding");
        } finally {
            binding.endContext();
        }
    }
}

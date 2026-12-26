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
package io.vidocq.kerckhoffs.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link CallerContext} SPI (huygens PLAN.md H6): the overlay bound on a
 * thread wins over the registered fallback, the restorer puts the previous
 * binding back, and binding empty is the cleared security context.
 */
class CallerContextTest {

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
    void withoutOverlayOrFallbackThereIsNoCaller() {
        assertFalse(CallerContext.isBound());
        assertTrue(CallerContext.currentCaller().isEmpty());
    }

    @Test
    void theFallbackAnswersWhenNoOverlayIsBound() {
        Principal caller = new Named("alice");
        CallerContext.fallback(() -> Optional.of(caller));

        assertFalse(CallerContext.isBound());
        assertEquals(Optional.of(caller), CallerContext.currentCaller());
    }

    @Test
    void aBoundOverlayWinsOverTheFallbackAndTheRestorerPutsThePreviousBack() {
        Principal fallback = new Named("alice");
        Principal bound = new Named("bob");
        CallerContext.fallback(() -> Optional.of(fallback));

        CallerContext.Restorer restorer = CallerContext.bind(Optional.of(bound));
        try {
            assertTrue(CallerContext.isBound());
            assertEquals(Optional.of(bound), CallerContext.currentCaller(), "the overlay wins");
        } finally {
            restorer.endContext();
        }

        assertFalse(CallerContext.isBound());
        assertEquals(Optional.of(fallback), CallerContext.currentCaller(), "the fallback answers again");
    }

    @Test
    void bindingEmptyIsTheClearedSecurityContext() {
        Principal fallback = new Named("alice");
        CallerContext.fallback(() -> Optional.of(fallback));

        CallerContext.Restorer restorer = CallerContext.bind(Optional.empty());
        try {
            assertTrue(CallerContext.isBound(), "an overlay is bound, even unauthenticated");
            assertTrue(CallerContext.currentCaller().isEmpty(), "unauthenticated wins over the fallback");
        } finally {
            restorer.endContext();
        }

        assertEquals(Optional.of(fallback), CallerContext.currentCaller());
    }

    @Test
    void nestedBindingsRestoreInReverseOrder() {
        Principal outer = new Named("outer");
        Principal inner = new Named("inner");

        CallerContext.Restorer first = CallerContext.bind(Optional.of(outer));
        CallerContext.Restorer second = CallerContext.bind(Optional.of(inner));
        try {
            assertEquals(Optional.of(inner), CallerContext.currentCaller());
        } finally {
            second.endContext();
        }
        try {
            assertEquals(Optional.of(outer), CallerContext.currentCaller());
        } finally {
            first.endContext();
        }

        assertFalse(CallerContext.isBound());
        assertTrue(CallerContext.currentCaller().isEmpty());
    }

    @Test
    void theOverlayIsPerThread() throws Exception {
        Principal caller = new Named("alice");
        CallerContext.Restorer restorer = CallerContext.bind(Optional.of(caller));
        try {
            var seen = new java.util.concurrent.atomic.AtomicReference<Optional<Principal>>();
            Thread thread = Thread.ofVirtual().start(() -> seen.set(CallerContext.currentCaller()));
            thread.join();

            assertTrue(seen.get().isEmpty(), "another thread sees no overlay");
            assertEquals(Optional.of(caller), CallerContext.currentCaller(), "the binding thread keeps its own");
        } finally {
            restorer.endContext();
        }
    }
}

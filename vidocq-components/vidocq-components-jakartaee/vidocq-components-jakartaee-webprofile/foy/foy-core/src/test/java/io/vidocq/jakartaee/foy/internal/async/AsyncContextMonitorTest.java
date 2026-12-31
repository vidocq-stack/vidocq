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
package io.vidocq.jakartaee.foy.internal.async;

import io.vidocq.jakartaee.foy.internal.HeldMonitor;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application receives the very {@code AsyncContext} ({@code startAsync()}, {@code getAsyncContext()}), so a
 * {@code synchronized} block of its own on it must not stall the container: the end of the cycle, a failure reported
 * by a worker thread and the pipeline thread that waits for the end all take the cycle's state.
 */
class AsyncContextMonitorTest {

    private static AsyncContextImpl newAsync() {
        return new AsyncContextImpl(null, null, new VidocqServletContext("/"), true);
    }

    @Test
    void completeReturnsWhileTheApplicationHoldsTheContext() throws Exception {
        var async = newAsync();
        try (var _ = HeldMonitor.on(async)) {
            HeldMonitor.within("complete()", async::complete);
            assertTrue(async.isCompleted());
        }
    }

    @Test
    void dispatchReturnsWhileTheApplicationHoldsTheContext() throws Exception {
        var async = newAsync();
        try (var _ = HeldMonitor.on(async)) {
            HeldMonitor.within("dispatch(path)", () -> async.dispatch("/next"));
            assertTrue(async.hasDispatch());
            assertEquals("/next", async.dispatchPath());
        }
    }

    @Test
    void aFailureIsReportedWhileTheApplicationHoldsTheContext() throws Exception {
        var async = newAsync();
        var failure = new IllegalStateException("a worker failed");
        try (var _ = HeldMonitor.on(async)) {
            HeldMonitor.within("fail()", () -> async.fail(failure));
            HeldMonitor.within("error()", () -> assertEquals(failure, async.error()));
        }
    }

    @Test
    void thePipelineThreadSeesTheEndOfTheCycleWhileTheApplicationHoldsTheContext() throws Exception {
        var async = newAsync();
        async.complete();
        try (var _ = HeldMonitor.on(async)) {
            HeldMonitor.within("the wait for the end of the cycle", () -> {
                assertEquals(AsyncContextImpl.CycleEnd.COMPLETE, async.awaitCycleEnd(() -> { }));
                async.endCycle();
            });
        }
    }

    @Test
    void aNewCycleHandsOverFromAContextTheApplicationHolds() throws Exception {
        var previous = newAsync();
        var next = newAsync();
        var told = new AtomicInteger();
        previous.addListener(new AsyncListener() {
            @Override public void onComplete(AsyncEvent event) { /* not the end of the request */ }
            @Override public void onTimeout(AsyncEvent event) { /* no timeout here */ }
            @Override public void onError(AsyncEvent event) { /* no failure here */ }
            @Override public void onStartAsync(AsyncEvent event) { told.incrementAndGet(); }
        });
        try (var _ = HeldMonitor.on(previous)) {
            HeldMonitor.within("the hand over to a new startAsync", () -> previous.handOverTo(next));
        }
        assertEquals(1, told.get(), "the listener of the first cycle was told about the new one");
    }
}

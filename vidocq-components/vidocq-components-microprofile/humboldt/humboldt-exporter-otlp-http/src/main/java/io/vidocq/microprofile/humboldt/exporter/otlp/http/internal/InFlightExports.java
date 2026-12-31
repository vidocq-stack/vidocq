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
package io.vidocq.microprofile.humboldt.exporter.otlp.http.internal;

import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.ExportContext;
import io.vidocq.microprofile.humboldt.sdk.common.FailureLog;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The exports of one OTLP sender that run at the same time, each on a virtual thread of its own, which holds a
 * connection to the collector (OTLP/HTTP) or a stream on it (OTLP/gRPC) until the batch is answered or has spent its
 * retries.
 *
 * <p>Bounded: while the collector does not answer, an export lasts its timeout times its attempts, and an exporter
 * called every few seconds would otherwise start threads and connections with no limit. A batch sent while
 * {@link #max()} exports still run is dropped at once: its result fails, it is counted ({@link #dropped()}), and a
 * {@link FailureLog} of its own says so at its bounded rate. Not the sender's: a batch dropped here says nothing of the
 * collector, and must not make the sender report, once an export succeeds, that the collector "works again". The
 * bound holds until the export's thread ends, not until its result completes: a caller that stops waiting fails the
 * result while the thread may still be retrying.</p>
 */
public final class InFlightExports {

    /** How many exports of one sender run at once by default. */
    public static final int DEFAULT_MAX = 8;

    private final int max;
    private final Semaphore running;
    private final FailureLog drops;
    private final AtomicLong dropped = new AtomicLong();
    /** The results of the exports started and not completed yet. */
    private final Set<CompletableResultCode> pending = ConcurrentHashMap.newKeySet();

    /**
     * @param max   how many exports run at once, at least 1
     * @param drops what logs a dropped batch: a log of its own, never the one of the collector's failures
     * @throws IllegalArgumentException if {@code max} is less than 1
     */
    public InFlightExports(int max, FailureLog drops) {
        this.max = checkMax(max);
        this.running = new Semaphore(max);
        this.drops = drops;
    }

    /**
     * Checks a bound on the exports run at once.
     *
     * @return {@code max}
     * @throws IllegalArgumentException if it is less than 1: no batch could ever be sent
     */
    public static int checkMax(int max) {
        if (max < 1) {
            throw new IllegalArgumentException("maxConcurrentExports must be at least 1: " + max);
        }
        return max;
    }

    /**
     * Runs {@code export} on a virtual thread under {@link ExportContext}, if fewer than {@link #max()} exports run;
     * otherwise drops the batch.
     *
     * @param target names the export in the warning, asked for only when it is logged
     * @param export sends the batch and completes the result it is given before it returns; a result it leaves
     *               incomplete counts as a failure
     * @return the result of the export, already failed when the batch is dropped
     */
    public CompletableResultCode start(Supplier<String> target, Consumer<CompletableResultCode> export) {
        CompletableResultCode result = new CompletableResultCode();
        if (!running.tryAcquire()) {
            long total = dropped.incrementAndGet();
            drops.failed(() -> target.get() + " skipped, its data is dropped: " + max
                    + " exports are still waiting for the collector (" + total + " batches dropped so far)");
            return result.fail();
        }
        pending.add(result);
        result.whenComplete(() -> pending.remove(result));
        boolean started = false;
        try {
            Thread.ofVirtual().start(ExportContext.wrap(() -> {
                CompletableResultCode outcome = new CompletableResultCode();
                try {
                    export.accept(outcome);
                } finally {
                    // Freed before the result completes: whoever sees it complete can start the next export at once.
                    running.release();
                    complete(result, outcome.isSuccess());
                }
            }));
            started = true;
        } finally {
            if (!started) {
                // No thread, no export: the slot goes back and the batch is lost, whatever the start threw.
                running.release();
                result.fail();
            }
        }
        return result;
    }

    private static void complete(CompletableResultCode result, boolean success) {
        if (success) {
            result.succeed();
        } else {
            result.fail();
        }
    }

    /** Completes once every export started so far is answered, or has failed for good. */
    public CompletableResultCode flush() {
        return CompletableResultCode.ofAll(List.copyOf(pending));
    }

    /** How many exports run at once at most. */
    public int max() {
        return max;
    }

    /** How many batches were dropped because {@link #max()} exports were running. */
    public long dropped() {
        return dropped.get();
    }
}

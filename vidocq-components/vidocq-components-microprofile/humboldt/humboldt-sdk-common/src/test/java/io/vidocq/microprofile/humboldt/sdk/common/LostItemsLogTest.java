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
package io.vidocq.microprofile.humboldt.sdk.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The items a batch processor loses are logged at a bounded rate (BUG-20261205-65). */
class LostItemsLogTest {

    private final ManualClock clock = new ManualClock();
    private final RecordingLogger logger = new RecordingLogger();

    private final class Processor extends AbstractBatchProcessor<String> {
        Processor(Function<List<String>, CompletableResultCode> export) {
            super("lossy", 1, 1, Duration.ofHours(1), export, CompletableResultCode::ofSuccess,
                    CompletableResultCode::ofSuccess, () -> new FailureLog(logger, clock));
        }
    }

    @Test
    void a_full_queue_is_logged_once_a_minute_and_not_once_an_item() throws InterruptedException {
        Semaphore exporting = new Semaphore(0);
        CountDownLatch release = new CountDownLatch(1);
        Processor processor = new Processor(_ -> {
            exporting.release();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return CompletableResultCode.ofSuccess();
        });
        processor.offer("exported");
        exporting.acquire();
        processor.offer("queued");

        for (int i = 0; i < 100; i++) {
            processor.offer("dropped");
        }
        clock.advance(Duration.ofMinutes(1));
        processor.offer("dropped");

        assertEquals(List.of("WARNING lossy queue full: item dropped",
                "WARNING lossy queue full: item dropped (99 other failures since the previous message)"), logger.lines);
        release.countDown();
        processor.shutdownBase();
    }

    @Test
    void an_exporter_that_throws_is_logged_once_a_minute_and_not_once_a_batch() {
        Processor processor = new Processor(_ -> {
            throw new IllegalStateException("broken exporter");
        });
        for (int i = 0; i < 5; i++) {
            processor.offer("item");
            processor.flushBase().join(10, TimeUnit.SECONDS);
        }
        processor.shutdownBase();

        assertEquals(List.of("WARNING Batch export failure lossy (1 items)"), logger.lines);
    }
}

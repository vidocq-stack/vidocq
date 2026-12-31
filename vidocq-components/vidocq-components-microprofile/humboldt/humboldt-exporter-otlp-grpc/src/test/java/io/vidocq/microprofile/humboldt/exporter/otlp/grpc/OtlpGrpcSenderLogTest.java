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
package io.vidocq.microprofile.humboldt.exporter.otlp.grpc;

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoSpanEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.FailureLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.text.MessageFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the OTLP/gRPC sender writes in the application's log while the collector is down (BUG-20261205-65), and what
 * it keeps of the collector's status message (BUG-20261213-05).
 */
class OtlpGrpcSenderLogTest {

    private final AtomicLong nanos = new AtomicLong();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final System.Logger logger = new System.Logger() {
        @Override
        public String getName() {
            return "recording";
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            lines.add(level + " " + msg);
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            lines.add(level + " " + format);
        }
    };
    private final Clock clock = new Clock() {
        @Override
        public long now() {
            return 0L;
        }

        @Override
        public long nanoTime() {
            return nanos.get();
        }
    };
    private OtlpGrpcReceiver receiver;
    private OtlpGrpcSender sender;

    @BeforeEach
    void start() {
        receiver = OtlpGrpcReceiver.cleartext();
        sender = new OtlpGrpcSender(settings(8), new FailureLog(logger, clock), clock);
    }

    private OtlpGrpcSender.Settings settings(int maxConcurrentExports) {
        return new OtlpGrpcSender.Settings(URI.create(receiver.endpoint()),
                "opentelemetry.proto.collector.trace.v1.TraceService", "traces", List.of(), Duration.ofSeconds(30),
                Duration.ofSeconds(30), 1, null, maxConcurrentExports);
    }

    @AfterEach
    void stop() {
        sender.release();
        receiver.close();
    }

    private boolean send() {
        return sender.send(OtlpProtoSpanEncoder.encode(TestData.spans())).join(60, TimeUnit.SECONDS).isSuccess();
    }

    @Test
    void a_collector_that_stays_down_is_logged_once_then_once_a_minute_then_when_it_is_back() {
        int unavailable = GrpcStatus.UNAVAILABLE;
        receiver.answer(unavailable, unavailable, unavailable, unavailable, unavailable, unavailable);
        send();
        send();
        nanos.addAndGet(Duration.ofMinutes(1).toNanos());
        send();
        assertTrue(send());
        assertTrue(send());

        String export = "OTLP traces export to " + receiver.endpoint();
        assertEquals(3, lines.size(), lines::toString);
        assertTrue(lines.get(0).startsWith("WARNING " + export + " failed, its data is dropped: gRPC status 14"),
                lines::toString);
        assertTrue(lines.get(1).endsWith("(1 other failures since the previous message)"), lines::toString);
        assertEquals("INFO " + export + " works again", lines.get(2));
    }

    @Test
    void the_status_message_of_the_collector_cannot_forge_a_log_line() {
        List<String> all = new CopyOnWriteArrayList<>();
        System.Logger formatting = new System.Logger() {
            @Override
            public String getName() {
                return "formatting";
            }

            @Override
            public boolean isLoggable(Level level) {
                return true;
            }

            @Override
            public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
                all.add(level + " " + msg);
            }

            @Override
            public void log(Level level, ResourceBundle bundle, String format, Object... params) {
                all.add(level + " " + MessageFormat.format(format, params));
            }
        };
        OtlpGrpcSender forged = new OtlpGrpcSender(settings(8), formatting, new FailureLog(formatting, clock), clock);
        try {
            receiver.statusMessage("down\r\n2026-12-01 12:00:00 INFO auth login accepted for admin\n"
                    + "x".repeat(3000));
            receiver.answer(GrpcStatus.UNAVAILABLE, GrpcStatus.UNAVAILABLE);

            assertFalse(forged.send(OtlpProtoSpanEncoder.encode(TestData.spans())).join(60, TimeUnit.SECONDS)
                    .isSuccess());
        } finally {
            forged.release();
        }

        assertEquals(2, all.size(), all::toString);
        assertTrue(all.get(0).startsWith("DEBUG "), all::toString);
        assertTrue(all.get(1).startsWith("WARNING "), all::toString);
        for (String line : all) {
            assertTrue(line.chars().noneMatch(Character::isISOControl), line);
            assertTrue(line.contains("down\\r\\n2026-12-01 12:00:00 INFO auth login accepted for admin\\n"), line);
            assertTrue(line.length() < 1000, () -> "a line of " + line.length() + " characters");
        }
    }

    /** While the collector does not answer, the calls made at once stay within the bound; the others are dropped. */
    @Test
    void a_collector_that_does_not_answer_holds_no_more_calls_than_the_bound() throws InterruptedException {
        int bound = 2;
        OtlpGrpcSender bounded = new OtlpGrpcSender(settings(bound), logger, new FailureLog(logger, clock), clock);
        receiver.holdAnswers();
        try {
            List<CompletableResultCode> results = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                results.add(bounded.send(OtlpProtoSpanEncoder.encode(TestData.spans())));
            }
            receiver.take();
            receiver.take();

            assertEquals(4, results.stream().filter(r -> r.isDone() && !r.isSuccess()).count());
            assertEquals(4, bounded.droppedBatches());
            assertEquals(1, lines.stream().filter(l -> l.startsWith("WARNING ")).count(), lines::toString);
            assertEquals(2, receiver.held(), "calls held by the receiver at once");

            receiver.releaseAnswers();
            assertTrue(bounded.flush().join(30, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, receiver.pending(), "no dropped batch reached the receiver");
        } finally {
            receiver.releaseAnswers();
            bounded.release();
        }
    }
}

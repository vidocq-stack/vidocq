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
package io.vidocq.microprofile.humboldt.sdk.log;

import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.log.bridge.HumboldtJulHandler;
import io.vidocq.microprofile.humboldt.sdk.log.data.LogRecordData;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The records an exporter logs while it exports are not exported in their turn: each of them would start the next
 * export, without end (BUG-20261205-65).
 */
class ExporterLogRecordsTest {

    private static final Logger EXPORTER_LOG = Logger.getLogger("com.example.exporter");
    private static final Logger APPLICATION_LOG = Logger.getLogger("com.example.shop");

    private final List<String> exported = new CopyOnWriteArrayList<>();

    /** Fails every batch and says so, as an exporter does when its collector is down. */
    private final LogRecordExporter failing = new LogRecordExporter() {
        @Override
        public CompletableResultCode export(Collection<LogRecordData> logs) {
            logs.forEach(logRecord -> exported.add(logRecord.body()));
            EXPORTER_LOG.warning("the collector is down");
            return CompletableResultCode.ofFailure();
        }

        @Override
        public CompletableResultCode flush() {
            EXPORTER_LOG.warning("nothing to flush");
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            EXPORTER_LOG.warning("closing");
            return CompletableResultCode.ofSuccess();
        }
    };

    private SdkLoggerProvider provider;
    private HumboldtJulHandler bridge;

    @BeforeEach
    void bridgeJul() {
        provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(BatchLogRecordProcessor.builder(failing).build())
                .build();
        bridge = new HumboldtJulHandler(provider);
        Logger.getLogger("").addHandler(bridge);
    }

    @AfterEach
    void unbridgeJul() {
        Logger.getLogger("").removeHandler(bridge);
        provider.close();
    }

    @Test
    void what_the_exporter_logs_on_the_batch_thread_is_not_exported() {
        APPLICATION_LOG.info("order 1");
        for (int i = 0; i < 5; i++) {
            provider.flush().join(10, TimeUnit.SECONDS);
        }
        APPLICATION_LOG.info("order 2");
        provider.close();

        assertEquals(List.of("order 1", "order 2"), exported,
                "the records of the application, the one emitted after a failed export included, and nothing else");
    }

    @Test
    void what_a_synchronous_exporter_logs_is_not_exported() {
        SdkLoggerProvider synchronous = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(failing))
                .build();
        HumboldtJulHandler handler = new HumboldtJulHandler(synchronous);
        APPLICATION_LOG.addHandler(handler);
        EXPORTER_LOG.addHandler(handler);
        try {
            APPLICATION_LOG.setUseParentHandlers(false);
            EXPORTER_LOG.setUseParentHandlers(false);
            APPLICATION_LOG.info("order 1");
            synchronous.flush();
            APPLICATION_LOG.info("order 2");
            synchronous.close();
        } finally {
            APPLICATION_LOG.setUseParentHandlers(true);
            EXPORTER_LOG.setUseParentHandlers(true);
            APPLICATION_LOG.removeHandler(handler);
            EXPORTER_LOG.removeHandler(handler);
        }

        assertEquals(List.of("order 1", "order 2"), exported);
    }

    /**
     * The threads of a bridged OpenTelemetry exporter, and the selector thread of the JDK client, are not Humboldt's:
     * what they log is known by its logger.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "io.opentelemetry.exporter.internal.http.HttpExporter",
            "io.opentelemetry.exporter.internal.grpc.GrpcExporter",
            "io.opentelemetry.exporter.sender.okhttp.internal.OkHttpHttpSender",
            "jdk.httpclient.HttpClient",
            "jdk.internal.httpclient.debug",
            "jdk.internal.httpclient.hpack.debug",
            "javax.net.ssl",
            "okhttp3.internal.http2.Http2"})
    void what_the_client_of_an_exporter_logs_on_its_own_threads_is_not_exported(String loggerName) {
        Logger.getLogger(loggerName).warning("connection refused");
        Logger.getLogger("io.opentelemetry.exporters").info("an application's logger");
        provider.close();

        assertEquals(List.of("an application's logger"), exported);
    }
}

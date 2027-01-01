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
package io.vidocq.runtime.extensions.microprofile.humboldt;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.LaunchMode;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A test launch sends nothing to the collector that only the application's files name: no collector runs for the
 * tests, so every export failed and Humboldt warned once per signal at the end of {@code mvn test}
 * (BUG-20270101-51). A run that names a collector itself still exports to it.
 */
class TestLaunchExportTest {

    /** The ordinal of {@code vidocq.properties}. */
    private static final int FILES = 105;
    /** The ordinal of the environment variables. */
    private static final int ENVIRONMENT = 300;
    /** The ordinal of the properties of the start, {@code @VidocqTest(properties)}. */
    private static final int START = 450;
    private static final String SDK_DISABLED = "otel.sdk.disabled";
    private static final String ENDPOINT = "otel.exporter.otlp.endpoint";
    private static final String TRACES_EXPORTER = "OTEL_TRACES_EXPORTER";
    private static final String METRICS_EXPORTER = "OTEL_METRICS_EXPORTER";
    private static final String LOGS_EXPORTER = "OTEL_LOGS_EXPORTER";
    private static final String TRACES_ENDPOINT = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT";
    /** The value of {@code otel.sdk.disabled} that switches the SDK on. */
    private static final String ENABLED = "false";
    private static final String OTLP = "otlp";
    private static final String NONE = "none";

    private static final Logger LOG = Logger.getLogger(HumboldtExtension.class.getName());

    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final Handler recorder = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            messages.add(logRecord.getMessage());
        }

        @Override
        public void flush() {
            // nothing buffered
        }

        @Override
        public void close() {
            // nothing to close
        }
    };

    @BeforeEach
    void recordMessages() {
        GlobalOpenTelemetry.resetForTest();
        LOG.addHandler(recorder);
    }

    @AfterEach
    void stopRecording() {
        LOG.removeHandler(recorder);
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void aTestLaunchSendsNothingToTheCollectorOfTheApplicationFiles() throws IOException, InterruptedException {
        try (Collector collector = new Collector()) {
            List<String> requests = run(collector, LaunchMode.TEST, Map.of(FILES, enabledTowards(collector)));

            assertEquals(List.of(), requests, "the export of the application's files was tried");
            assertTrue(messages.stream().anyMatch(message -> message.contains("not exported over OTLP")),
                    messages::toString);
        }
    }

    @Test
    void aTestLaunchThatNamesTheCollectorInItsPropertiesExportsToIt() throws IOException, InterruptedException {
        try (Collector collector = new Collector()) {
            List<String> requests = run(collector, LaunchMode.TEST, Map.of(FILES, Map.of(SDK_DISABLED, ENABLED),
                    START, Map.of(ENDPOINT, collector.endpoint())));

            assertTrue(requests.contains("/v1/traces"), requests::toString);
            assertTrue(messages.stream().noneMatch(message -> message.contains("not exported over OTLP")),
                    messages::toString);
        }
    }

    @Test
    void theRunningApplicationExportsToTheCollectorOfItsFiles() throws IOException, InterruptedException {
        try (Collector collector = new Collector()) {
            List<String> requests = run(collector, LaunchMode.PROD, Map.of(FILES, enabledTowards(collector)));

            assertTrue(requests.contains("/v1/traces"), requests::toString);
        }
    }

    @Test
    void theFilesAloneTurnEveryOtlpSignalOff() {
        Map<String, String> env = new HashMap<>(Map.of(TRACES_EXPORTER, OTLP));

        List<String> off = TestLaunchExport.turnOffThePackagedCollector(env, _ -> false);

        assertEquals(List.of("traces", "metrics", "logs"), off);
        assertEquals(Map.of(TRACES_EXPORTER, NONE, METRICS_EXPORTER, NONE, LOGS_EXPORTER, NONE), env);
    }

    @Test
    void aSignalThatDoesNotGoOverOtlpIsLeftAsItIs() {
        Map<String, String> env = new HashMap<>(Map.of(TRACES_EXPORTER, "in-memory", METRICS_EXPORTER, "logging",
                LOGS_EXPORTER, NONE));

        assertEquals(List.of(), TestLaunchExport.turnOffThePackagedCollector(env, _ -> false));
        assertEquals("in-memory", env.get(TRACES_EXPORTER));
        assertEquals("logging", env.get(METRICS_EXPORTER));
    }

    @Test
    void aRunThatSwitchesTheSdkOnOrNamesTheEndpointKeepsEverySignal() {
        for (String key : List.of("OTEL_SDK_DISABLED", "OTEL_EXPORTER_OTLP_ENDPOINT")) {
            Map<String, String> env = new HashMap<>();

            assertEquals(List.of(), TestLaunchExport.turnOffThePackagedCollector(env, key::equals), key);
            assertEquals(Map.of(), env, key);
        }
    }

    @Test
    void aRunThatNamesTheEndpointOrTheExporterOfOneSignalKeepsThatSignal() {
        Map<String, String> env = new HashMap<>();

        List<String> off = TestLaunchExport.turnOffThePackagedCollector(env,
                Set.of(TRACES_ENDPOINT, LOGS_EXPORTER)::contains);

        assertEquals(List.of("metrics"), off);
        assertEquals(Map.of(METRICS_EXPORTER, NONE), env);
    }

    @Test
    void theSourcesOfTheRunAreTheEnvironmentAndAbove() {
        VidocqConfig config = config(Map.of(FILES, Map.of(ENDPOINT, "http://files:4318"),
                ENVIRONMENT, Map.of(TRACES_ENDPOINT, "http://environment:4318"),
                START, Map.of(SDK_DISABLED, ENABLED)));

        var explicit = TestLaunchExport.explicitIn(config);

        assertFalse(explicit.test("OTEL_EXPORTER_OTLP_ENDPOINT"), "a key of the files");
        assertTrue(explicit.test(TRACES_ENDPOINT), "the environment form");
        assertTrue(explicit.test("OTEL_SDK_DISABLED"), "the property form");
        assertFalse(explicit.test(LOGS_EXPORTER), "set nowhere");
    }

    /** What {@code vidocq extension add telemetry-humboldt} writes, towards {@code collector}. */
    private static Map<String, String> enabledTowards(Collector collector) {
        return Map.of(SDK_DISABLED, ENABLED, ENDPOINT, collector.endpoint(),
                "otel.exporter.otlp.protocol", "http/protobuf", "otel.exporter.otlp.timeout", "2000");
    }

    /** Starts the extension in {@code mode} over {@code sources}, records a span, stops it: the requests received. */
    private static List<String> run(Collector collector, LaunchMode mode, Map<Integer, Map<String, String>> sources) {
        VidocqConfig config = config(sources);
        HumboldtExtension extension = new HumboldtExtension();
        extension.configure(config);
        extension.onStart(context(config, mode));
        try {
            GlobalOpenTelemetry.get().getTracer("bug-20270101-51").spanBuilder("a test").startSpan().end();
        } finally {
            extension.onStop();
        }
        return collector.paths();
    }

    private static ExtensionContext context(VidocqConfig config, LaunchMode mode) {
        return new ExtensionContext() {
            @Override
            public BeanManager beanManager() {
                return null;
            }

            @Override
            public VidocqConfig config() {
                return config;
            }

            @Override
            public LaunchMode launchMode() {
                return mode;
            }
        };
    }

    /** A configuration of {@code sources}, by ordinal: the highest that holds a key answers it. */
    private static VidocqConfig config(Map<Integer, Map<String, String>> sources) {
        List<ConfigSource> ordered = new ArrayList<>();
        sources.forEach((ordinal, properties) -> ordered.add(source(ordinal, properties)));
        ordered.sort(Comparator.comparingInt(ConfigSource::getOrdinal).reversed());
        return new VidocqConfig() {
            @Override
            public Optional<String> getValue(String key) {
                return ordered.stream().map(source -> source.getValue(key)).filter(Objects::nonNull).findFirst();
            }

            @Override
            public <T> Optional<T> getValue(String key, Class<T> type) {
                return getValue(key).map(type::cast);
            }

            @Override
            public <T> List<T> getValues(String key, Class<T> elementType) {
                return List.of();
            }

            @Override
            public Iterable<String> getPropertyNames() {
                Map<String, String> all = new LinkedHashMap<>();
                ordered.forEach(source -> all.putAll(source.getProperties()));
                return all.keySet();
            }

            @Override
            public Iterable<ConfigSource> getConfigSources() {
                return ordered;
            }
        };
    }

    private static ConfigSource source(int ordinal, Map<String, String> properties) {
        return new ConfigSource() {
            @Override
            public String getName() {
                return "source " + ordinal;
            }

            @Override
            public int getOrdinal() {
                return ordinal;
            }

            @Override
            public String getValue(String key) {
                return properties.get(key);
            }

            @Override
            public Set<String> getPropertyNames() {
                return properties.keySet();
            }
        };
    }

    /** A collector on the loopback: it answers 200 to every request and keeps the path of each. */
    private static final class Collector implements AutoCloseable {

        private final ServerSocket server;
        private final List<String> paths = new CopyOnWriteArrayList<>();
        private final Thread acceptor;

        Collector() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            acceptor = Thread.ofVirtual().start(this::accept);
        }

        /** The path of each request received so far. */
        List<String> paths() {
            return List.copyOf(paths);
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        private void accept() {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> answer(socket));
                } catch (IOException _) {
                    return;
                }
            }
        }

        private void answer(Socket socket) {
            try (socket; InputStream in = new BufferedInputStream(socket.getInputStream());
                 OutputStream out = socket.getOutputStream()) {
                for (String request = line(in); request != null && !request.isEmpty(); request = line(in)) {
                    int length = 0;
                    for (String header = line(in); header != null && !header.isEmpty(); header = line(in)) {
                        if (header.regionMatches(true, 0, "content-length:", 0, 15)) {
                            length = Integer.parseInt(header.substring(15).strip());
                        }
                    }
                    in.readNBytes(length);
                    paths.add(request.split(" ", 3)[1]);
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            } catch (IOException _) {
                // the client went away
            }
        }

        private static String line(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            for (int c = in.read(); c != -1; c = in.read()) {
                if (c == '\n') {
                    return line.toString().strip();
                }
                line.append((char) c);
            }
            return line.isEmpty() ? null : line.toString();
        }

        @Override
        public void close() throws IOException, InterruptedException {
            server.close();
            acceptor.join(5_000);
        }
    }
}

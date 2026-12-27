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
package io.vidocq.runtime.soak.driver;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoakDriverTest {

    @TempDir
    Path results;

    @Test
    void percentilesAreTakenFromTheWindowAndTheWindowStartsAgain() {
        Window window = new Window();
        for (int i = 1; i <= 1_000; i++) {
            window.answered(i * 1_000L);
        }
        window.failed("GET /x: 500");

        Sample sample = window.drainInto(new Sample(10));

        assertEquals(1_001, sample.get("requests"));
        assertEquals(1, sample.get("errors"));
        assertEquals(500, sample.get("p50_us"));
        assertEquals(990, sample.get("p99_us"));
        assertEquals(999, sample.get("p999_us"));
        assertEquals(0, window.drainInto(new Sample(20)).get("requests"));
    }

    @Test
    void theSettingsOfARunComeFromTheEnvironment() {
        Settings defaults = SoakDriver.settings(Map.of());
        assertEquals(Duration.ofMinutes(30), defaults.duration());
        assertEquals(Duration.ofMinutes(5), defaults.warmUp());
        assertNull(defaults.secureTarget());
        assertNull(defaults.certificate());

        Settings day = SoakDriver.settings(Map.of("SOAK_DURATION", "PT24H", "SOAK_USERS", "8",
                "SOAK_SECURE_TARGET", "https://app:8443", "SOAK_CERTIFICATE", "/results/tls/cert.pem"));
        assertEquals(Duration.ofMinutes(30), day.warmUp());
        assertEquals(8, day.users());
        assertEquals(URI.create("https://app:8443"), day.secureTarget());
        assertEquals(Path.of("/results/tls/cert.pem"), day.certificate());

        assertEquals(Duration.ofMinutes(1), SoakDriver.settings(Map.of("SOAK_WARMUP", "PT1M")).warmUp());
        assertTrue(defaults.forcedCollections());
        assertFalse(SoakDriver.settings(Map.of("SOAK_FORCED_GC", "false")).forcedCollections());
        assertFalse(defaults.releaseMargins());
        assertTrue(SoakDriver.settings(Map.of("SOAK_RELEASE", "true")).releaseMargins());
    }

    @Test
    void theMetricsOfTheApplicationBecomeColumns() {
        Sample sample = SoakDriver.withMetrics(new Sample(10), "rss_kb=1234\nthreads=40\n");

        assertEquals(1234, sample.get("rss_kb"));
        assertEquals(40, sample.get("threads"));
    }

    @Test
    void aRunWritesItsSeriesAndCountsAnUnexpectedStatus() throws Exception {
        HttpServer server = stub(500);
        try {
            SoakDriver driver = new SoakDriver(new Settings(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Duration.ofSeconds(3),
                    Duration.ofSeconds(1), Duration.ZERO, 2, Duration.ofMillis(5), results));

            Verdict verdict = driver.run();

            assertEquals(Verdict.Outcome.FAILED, verdict.outcome(), verdict.report());
            List<Sample> series = Sample.parseCsv(Files.readString(results.resolve("samples.csv")));
            assertTrue(series.stream().mapToDouble(s -> s.get("errors")).sum() > 0);
            assertTrue(series.stream().anyMatch(s -> s.has("drained")), "a last sample once the load stopped");
            assertTrue(Files.readString(results.resolve("errors.log")).contains("500"));
            assertTrue(Files.readString(results.resolve("verdict.txt")).contains("FAILED"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void aBodyThatNeverEndsIsAnError() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).build();

            assertThrows(IOException.class,
                    () -> Exchange.send(client, request, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(1)));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    /** Answers every request with {@code status}, and the metrics with one measure. */
    private static HttpServer stub(int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            boolean metrics = exchange.getRequestURI().getPath().equals("/soak/metrics");
            byte[] body = (metrics ? "rss_kb=1000\npool_active=0\n" : "no").getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(metrics ? 200 : status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }
}

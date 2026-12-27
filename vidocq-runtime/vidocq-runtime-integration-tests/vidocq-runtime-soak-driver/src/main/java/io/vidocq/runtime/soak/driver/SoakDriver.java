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

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runs a soak: the users load the application, a sample of its measures and of the latencies is taken every period and
 * written at once, so an interrupted run keeps its series; the load stops, a last sample is taken, and the series is
 * judged.
 *
 * <p>From the environment: {@code SOAK_TARGET}, {@code SOAK_DURATION} (ISO-8601, {@code PT24H}), {@code SOAK_PERIOD},
 * {@code SOAK_WARMUP}, {@code SOAK_USERS}, {@code SOAK_THINK}, {@code SOAK_RESULTS}, {@code SOAK_SECURE_TARGET},
 * {@code SOAK_CERTIFICATE}, {@code SOAK_FORCED_GC} ({@code false} leaves the collector alone during the load), {@code SOAK_RELEASE}
 * ({@code true} judges the memory with the margins of a release run). The exit status is 0 when the
 * run passed, 1 when it failed, 2 when it was too short to judge.</p>
 */
public final class SoakDriver {

    /** A collection is asked for every that many samples: at one sample every 10 s, every 2 minutes. */
    private static final int SAMPLES_PER_COLLECTION = 12;

    private static final Duration DRAIN = Duration.ofSeconds(15);

    private final Settings settings;
    private final Window window = new Window();
    private final Watch watch = new Watch();
    private final List<Sample> series = new ArrayList<>();

    public SoakDriver(Settings settings) {
        this.settings = settings;
    }

    static void main() throws IOException, InterruptedException {
        Verdict verdict = new SoakDriver(settings(System.getenv())).run();
        System.getLogger(SoakDriver.class.getName()).log(System.Logger.Level.INFO, verdict.report());
        System.exit(switch (verdict.outcome()) {
            case PASSED -> 0;
            case FAILED -> 1;
            case INCONCLUSIVE -> 2;
        });
    }

    static Settings settings(Map<String, String> environment) {
        Duration duration = Duration.parse(environment.getOrDefault("SOAK_DURATION", "PT30M"));
        String warmUp = environment.get("SOAK_WARMUP");
        return new Settings(
                URI.create(environment.getOrDefault("SOAK_TARGET", "http://127.0.0.1:8080")),
                duration,
                Duration.parse(environment.getOrDefault("SOAK_PERIOD", "PT10S")),
                warmUp == null ? defaultWarmUp(duration) : Duration.parse(warmUp),
                Integer.parseInt(environment.getOrDefault("SOAK_USERS", "32")),
                Duration.parse(environment.getOrDefault("SOAK_THINK", "PT0.05S")),
                Path.of(environment.getOrDefault("SOAK_RESULTS", "soak-results")),
                environment.containsKey("SOAK_SECURE_TARGET")
                        ? URI.create(environment.get("SOAK_SECURE_TARGET")) : null,
                environment.containsKey("SOAK_CERTIFICATE") ? Path.of(environment.get("SOAK_CERTIFICATE")) : null,
                Boolean.parseBoolean(environment.getOrDefault("SOAK_FORCED_GC", "true")),
                Boolean.parseBoolean(environment.getOrDefault("SOAK_RELEASE", "false")));
    }

    /** One virtual thread per user: in clear, over TLS with HTTP/1.1, over TLS with HTTP/2, in turn. */
    private List<Thread> startUsers(SSLContext tls, long end) {
        List<Thread> users = new ArrayList<>();
        for (int i = 0; i < settings.users(); i++) {
            int kind = tls == null ? 0 : i % 3;
            users.add(Thread.ofVirtual().name("soak-user-" + i).start(new User(
                    kind == 0 ? settings.target() : settings.secureTarget(),
                    kind == 2 ? HttpClient.Version.HTTP_2 : HttpClient.Version.HTTP_1_1,
                    kind == 0 ? null : tls, settings.think(), window, end)));
        }
        return users;
    }

    /** A twentieth of the run, at least 5 minutes, at most 30. */
    private static Duration defaultWarmUp(Duration duration) {
        long seconds = Math.clamp(duration.toSeconds() / 20, 300, 1800);
        return Duration.ofSeconds(seconds);
    }

    public Verdict run() throws IOException, InterruptedException {
        Files.createDirectories(settings.results());
        try (HttpClient sampler = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            awaitTarget(sampler);
            SSLContext tls = settings.secureTarget() == null ? null : trusting(settings.certificate());
            long start = System.nanoTime();
            long end = start + settings.duration().toNanos();
            List<Thread> users = startUsers(tls, end);
            long next = start + settings.period().toNanos();
            int taken = 0;
            while (next <= end) {
                Thread.sleep(Duration.ofNanos(Math.max(0, next - System.nanoTime())));
                taken++;
                Sample sample = new Sample(Duration.ofNanos(next - start).toSeconds());
                keep(measured(sampler, window.drainInto(sample),
                        settings.forcedCollections() && taken % SAMPLES_PER_COLLECTION == 1));
                next += settings.period().toNanos();
            }
            for (Thread user : users) {
                if (!user.join(Duration.ofSeconds(60))) {
                    window.failed("a user still waits for an answer after the end of the run: " + user.getName());
                    user.interrupt();
                }
            }
            // The connections of the users are closed: give the application the time to end what they held.
            Thread.sleep(settings.duration().compareTo(Duration.ofMinutes(1)) < 0 ? Duration.ZERO : DRAIN);
            Sample last = new Sample(Duration.ofNanos(System.nanoTime() - start).toSeconds()).with("drained", 1);
            Sample rest = window.drainInto(last);
            keep(measured(sampler, rest, true));
        }
        Verdict verdict = Verdict.of(series, settings.warmUp().toSeconds(),
                settings.releaseMargins() ? Verdict.Margins.RELEASE : Verdict.Margins.NIGHTLY);
        Files.writeString(settings.results().resolve("verdict.txt"), verdict.report());
        return verdict;
    }

    /** A TLS context that trusts {@code certificate}, a PEM file, and nothing else. */
    private static SSLContext trusting(Path certificate) throws IOException {
        try (InputStream pem = Files.newInputStream(certificate)) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("application",
                    CertificateFactory.getInstance("X.509").generateCertificate(pem));
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot trust " + certificate, e);
        }
    }

    private void awaitTarget(HttpClient sampler) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            try {
                metrics(sampler, false);
                return;
            } catch (IOException e) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("the application does not answer at " + settings.target(), e);
                }
                Thread.sleep(500);
            }
        }
    }

    private Sample measured(HttpClient sampler, Sample sample, boolean collect) throws InterruptedException {
        try {
            return withMetrics(sample, metrics(sampler, collect));
        } catch (IOException | NumberFormatException e) {
            log("sample at " + sample.seconds() + " s: " + e);
            return sample.with("sample_failed", 1);
        }
    }

    private String metrics(HttpClient sampler, boolean collect) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(settings.target().resolve("/soak/metrics?gc=" + collect))
                .timeout(Duration.ofSeconds(30)).build();
        HttpResponse<String> response = Exchange.send(sampler, request,
                HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(30));
        if (response.statusCode() != 200) {
            throw new IOException("/soak/metrics answered " + response.statusCode());
        }
        return response.body();
    }

    static Sample withMetrics(Sample sample, String metrics) {
        Sample filled = sample;
        for (String line : metrics.lines().toList()) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                filled = filled.with(line.substring(0, equals), Double.parseDouble(line.substring(equals + 1).strip()));
            }
        }
        return filled;
    }

    private void keep(Sample sample) throws IOException {
        series.add(sample);
        // The whole file each time: the columns are those of every sample met so far.
        // Written beside, then moved: a run that dies while writing keeps the series it had.
        Path written = settings.results().resolve("samples.csv.tmp");
        Files.writeString(written, Sample.toCsv(series));
        Files.move(written, settings.results().resolve("samples.csv"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        if (!sample.has("drained")) {
            for (String line : watch.add(sample)) {
                append("watch.log", line);
            }
        }
        for (String message : window.drainMessages()) {
            log("at " + sample.seconds() + " s: " + message);
        }
    }

    private void log(String message) {
        append("errors.log", message);
    }

    private void append(String file, String message) {
        try {
            Files.writeString(settings.results().resolve(file), Instant.now() + " " + message + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

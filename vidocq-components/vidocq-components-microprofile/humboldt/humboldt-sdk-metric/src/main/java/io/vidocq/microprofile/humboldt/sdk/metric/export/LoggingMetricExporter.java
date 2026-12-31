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
package io.vidocq.microprofile.humboldt.sdk.metric.export;

import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.LogText;
import io.vidocq.microprofile.humboldt.sdk.metric.data.MetricData;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exporter that writes each {@link MetricData} as one text line to an
 * {@link OutputStream} (stdout by default, or a file).
 *
 * <p>Format: {@code <name> <description> <unit> <instrumentType>} — compatible
 * with the MP Telemetry Metrics TCK fixture ({@code JvmMemoryTest}, {@code JvmCpuTest},
 * etc.), which matches lines via {@code String.contains(name+description+unit+type)}.</p>
 *
 * <p>Used when {@code OTEL_METRICS_EXPORTER=logging} is active.
 * The file path may be:</p>
 * <ul>
 *   <li>provided explicitly via {@link #toFile(Path)}</li>
 *   <li>resolved from the system property {@code mptelemetry.tck.log.file.path}
 *       (used by the Metrics TCK)</li>
 *   <li>{@code System.out} as a fallback ({@link #toStdout()})</li>
 * </ul>
 */
public final class LoggingMetricExporter implements MetricExporter {

    private final Writer writer;
    private final boolean closeOnShutdown;
    private final ReentrantLock writeLock = new ReentrantLock();
    private volatile boolean closed;

    private LoggingMetricExporter(Writer writer, boolean closeOnShutdown) {
        this.writer = writer;
        this.closeOnShutdown = closeOnShutdown;
    }

    public static LoggingMetricExporter toStdout() {
        Writer w = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8)); // NOSONAR java:S106 - the stdout exporter exists to write to the standard output
        return new LoggingMetricExporter(w, false);
    }

    public static LoggingMetricExporter toFile(Path path) {
        try {
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            Writer w = new BufferedWriter(new OutputStreamWriter(
                    Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND),
                    StandardCharsets.UTF_8));
            return new LoggingMetricExporter(w, true);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Default factory used by {@code HumboldtAutoConfigure} when
     * {@code OTEL_METRICS_EXPORTER=logging}. Reads the system property
     * {@code mptelemetry.tck.log.file.path}; if absent, writes to stdout.
     */
    public static LoggingMetricExporter create() {
        String path = System.getProperty("mptelemetry.tck.log.file.path");
        if (path == null || path.isEmpty()) return toStdout();
        return toFile(Path.of(path));
    }

    @Override
    public CompletableResultCode export(Collection<MetricData> metrics) {
        if (closed) return CompletableResultCode.ofFailure();
        writeLock.lock();
        try {
            for (MetricData m : metrics) {
                // Format aligned with the MP Telemetry Metrics TCK expectation
                // (MetricsReader.assertLogMessage looks for
                // "name=X, description=Y, unit=Z, type=W" via String.contains).
                // Each text goes through LogText.escape: a line break cannot add a line of its own.
                String line = "name=" + LogText.escape(m.name())
                        + ", description=" + LogText.escape(m.description())
                        + ", unit=" + LogText.escape(m.unit())
                        + ", type=" + toMetricDataType(m);
                writer.write(line);
                writer.write('\n');
            }
            writer.flush();
            return CompletableResultCode.ofSuccess();
        } catch (IOException _) {
            return CompletableResultCode.ofFailure();
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Maps humboldt InstrumentType to the {@code MetricDataType.toString()} expected
     * by the TCK fixtures. OTel SDK names: LONG_SUM, DOUBLE_SUM, HISTOGRAM,
     * EXPONENTIAL_HISTOGRAM, SUMMARY, LONG_GAUGE, DOUBLE_GAUGE.
     */
    private static String toMetricDataType(MetricData m) {
        boolean isDouble = !m.points().isEmpty()
                && m.points().get(0) instanceof io.vidocq.microprofile.humboldt.sdk.metric.data.DoublePointData;
        return switch (m.instrumentType()) {
            case COUNTER, UP_DOWN_COUNTER, OBSERVABLE_COUNTER, OBSERVABLE_UP_DOWN_COUNTER ->
                    isDouble ? "DOUBLE_SUM" : "LONG_SUM";
            case HISTOGRAM -> "HISTOGRAM";
            case GAUGE, OBSERVABLE_GAUGE -> isDouble ? "DOUBLE_GAUGE" : "LONG_GAUGE";
        };
    }

    @Override
    public CompletableResultCode flush() {
        if (closed) return CompletableResultCode.ofFailure();
        writeLock.lock();
        try { writer.flush(); return CompletableResultCode.ofSuccess(); }
        catch (IOException _) { return CompletableResultCode.ofFailure(); }
        finally { writeLock.unlock(); }
    }

    @Override
    public CompletableResultCode shutdown() {
        if (closed) return CompletableResultCode.ofSuccess();
        closed = true;
        writeLock.lock();
        try {
            writer.flush();
            if (closeOnShutdown) writer.close();
            return CompletableResultCode.ofSuccess();
        } catch (IOException _) {
            return CompletableResultCode.ofFailure();
        } finally {
            writeLock.unlock();
        }
    }
}

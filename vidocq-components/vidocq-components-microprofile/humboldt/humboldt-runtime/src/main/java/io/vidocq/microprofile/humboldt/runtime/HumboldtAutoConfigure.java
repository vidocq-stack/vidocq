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
package io.vidocq.microprofile.humboldt.runtime;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpHttpExporterBuilder;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpHttpLogExporter;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpHttpMetricExporter;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpHttpSpanExporter;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol;
import io.vidocq.microprofile.humboldt.propagator.w3c.W3CPropagators;
import io.vidocq.microprofile.humboldt.sdk.common.Releasable;
import io.vidocq.microprofile.humboldt.sdk.common.Resource;
import io.vidocq.microprofile.humboldt.sdk.log.BatchLogRecordProcessor;
import io.vidocq.microprofile.humboldt.sdk.log.SdkLoggerProvider;
import io.vidocq.microprofile.humboldt.sdk.log.SimpleLogRecordProcessor;
import io.vidocq.microprofile.humboldt.sdk.log.bridge.HumboldtJulHandler;
import io.vidocq.microprofile.humboldt.sdk.log.export.InMemoryLogRecordExporter;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordExporter;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordProcessor;
import io.vidocq.microprofile.humboldt.sdk.log.export.LoggingLogRecordExporter;
import io.vidocq.microprofile.humboldt.sdk.metric.PeriodicMetricReader;
import io.vidocq.microprofile.humboldt.sdk.metric.SdkMeterProvider;
import io.vidocq.microprofile.humboldt.sdk.metric.export.InMemoryMetricExporter;
import io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.BatchSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.SdkTracerProvider;
import io.vidocq.microprofile.humboldt.sdk.trace.SimpleSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.export.InMemorySpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.export.LoggingSpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.opentelemetry.api.common.AttributeKey.stringKey;

/**
 * Autoconfig facade — reads {@code OTEL_*} env vars and assembles a
 * ready-to-use {@link AutoConfiguredHumboldt}.
 *
 * <p>Supported env vars (M6c MVP):</p>
 * <ul>
 *   <li>{@code OTEL_SERVICE_NAME} — default {@code "humboldt"}</li>
 *   <li>{@code OTEL_RESOURCE_ATTRIBUTES} — comma-separated {@code key=value} pairs</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_ENDPOINT} — default {@code http://localhost:4318} ({@code http://localhost:4317}
 *       over {@code grpc}); over OTLP/HTTP the signal path ({@code /v1/traces}, ...) is appended to it, without
 *       its final slash if it has one; over gRPC it is used as it is</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_TRACES_ENDPOINT} / {@code _METRICS_ENDPOINT} / {@code _LOGS_ENDPOINT} — per-signal
 *       overrides, used as they are</li>
 *   <li>{@code OTEL_TRACES_EXPORTER} / {@code OTEL_METRICS_EXPORTER} / {@code OTEL_LOGS_EXPORTER} — {@code otlp} (default) | {@code none} | {@code in-memory} | {@code logging}</li>
 *   <li>{@code OTEL_TRACES_SAMPLER} — {@code parentbased_always_on} (default) | {@code always_on} | {@code always_off}
 *       | {@code traceidratio} | {@code parentbased_always_off} | {@code parentbased_traceidratio}</li>
 *   <li>{@code OTEL_TRACES_SAMPLER_ARG} — ratio (double) for {@code traceidratio}</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_HEADERS} — comma-separated {@code key=value} pairs (gRPC metadata over
 *       {@code grpc})</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_PROTOCOL} — {@code http/protobuf} (default) | {@code http/json} | {@code grpc};
 *       any other value is refused. {@code grpc} needs {@code humboldt-exporter-otlp-grpc}, which this module
 *       reads only {@code requires static}: without it, the start fails with a message that names it</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_TRACES_PROTOCOL} / {@code _METRICS_PROTOCOL} / {@code _LOGS_PROTOCOL} —
 *       per-signal overrides</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_TIMEOUT} — milliseconds, default {@code 10000}: the timeout of each OTLP/HTTP
 *       request, the deadline of each gRPC call; {@code OTEL_EXPORTER_OTLP_TRACES_TIMEOUT} / {@code _METRICS_TIMEOUT}
 *       / {@code _LOGS_TIMEOUT} override it per signal. A value that is not a positive number is refused</li>
 * </ul>
 *
 * <p>An exporter or sampler name that is not in these lists is ignored, with a warning that names the key and the
 * accepted values: the default applies, as OpenTelemetry asks for an enum value the implementation does not
 * recognize.</p>
 *
 * <p>The protocol, the endpoint and the timeout of a signal are read only when its exporter is {@code otlp}. When no
 * protocol is set, Humboldt exports {@code http/protobuf}, the OpenTelemetry SDK default.</p>
 *
 * <p>Deferred to M7: {@code MP_TELEMETRY_SDK_DISABLED}, {@code MP_TELEMETRY_PROPAGATORS}.</p>
 */
public final class HumboldtAutoConfigure {

    private static final Logger LOG = System.getLogger(HumboldtAutoConfigure.class.getName());
    private static final String DEFAULT_ENDPOINT = "http://localhost:4318";
    /** The OTLP/gRPC endpoint of a collector on this host, the OpenTelemetry SDK default for {@code grpc}. */
    private static final String DEFAULT_GRPC_ENDPOINT = "http://localhost:4317";
    /** The OpenTelemetry SDK default of {@code OTEL_EXPORTER_OTLP_TIMEOUT}. */
    private static final Duration DEFAULT_OTLP_TIMEOUT = Duration.ofSeconds(10);
    static final String OTLP_HEADERS = "OTEL_EXPORTER_OTLP_HEADERS";
    private static final String OTLP_ENDPOINT = "OTEL_EXPORTER_OTLP_ENDPOINT";
    /** Exporter name ({@code OTEL_*_EXPORTER}) of the OTLP exporter, the OpenTelemetry default. */
    private static final String OTLP = "otlp";
    /** Exporter name ({@code OTEL_*_EXPORTER}) that disables the signal's exporter. */
    private static final String NONE = "none";
    /** Exporter name ({@code OTEL_*_EXPORTER}) that keeps the signal's data in memory, for tests. */
    private static final String IN_MEMORY = "in-memory";
    /** Exporter name ({@code OTEL_*_EXPORTER}) that logs the signal's data (debugging exporter). */
    private static final String LOGGING = "logging";
    private static final List<String> EXPORTERS = List.of(OTLP, NONE, IN_MEMORY, LOGGING);
    private static final String ALWAYS_ON = "always_on";
    private static final String ALWAYS_OFF = "always_off";
    private static final String TRACE_ID_RATIO = "traceidratio";
    private static final String PARENT_BASED_ALWAYS_ON = "parentbased_always_on";
    private static final String PARENT_BASED_ALWAYS_OFF = "parentbased_always_off";
    private static final String PARENT_BASED_TRACE_ID_RATIO = "parentbased_traceidratio";
    private static final List<String> SAMPLERS = List.of(ALWAYS_ON, ALWAYS_OFF, TRACE_ID_RATIO,
            PARENT_BASED_ALWAYS_ON, PARENT_BASED_ALWAYS_OFF, PARENT_BASED_TRACE_ID_RATIO);

    private HumboldtAutoConfigure() {}

    public static AutoConfiguredHumboldt configure() {
        return configure(EnvConfig.system(), List.of());
    }

    public static AutoConfiguredHumboldt configure(EnvConfig env) {
        return configure(env, List.of());
    }

    /**
     * Variant with additional span exporters — extension point for external
     * harnesses (Arquillian TCK) that need to inject a {@link SpanExporter}
     * into the trace pipeline dynamically without going through env vars.
     * Each additional exporter is attached via a
     * {@link SimpleSpanProcessor} (synchronous export, required by TCKs that
     * make immediate assertions after {@code span.end()}).
     */
    public static AutoConfiguredHumboldt configure(EnvConfig env, List<SpanExporter> extraSpanExporters) {
        return configure(env, extraSpanExporters, null);
    }

    public static AutoConfiguredHumboldt configure(EnvConfig env,
                                                    List<SpanExporter> extraSpanExporters,
                                                    Sampler overrideSampler) {
        return configure(env, extraSpanExporters, overrideSampler, null);
    }

    /**
     * Variant with sampler override + propagators override, without additional metric exporters.
     *
     * @see #configure(EnvConfig, List, Sampler, ContextPropagators, List)
     */
    public static AutoConfiguredHumboldt configure(EnvConfig env,
                                                    List<SpanExporter> extraSpanExporters,
                                                    Sampler overrideSampler,
                                                    ContextPropagators overridePropagators) {
        return configure(env, extraSpanExporters, overrideSampler, overridePropagators, null);
    }

    /**
     * Full variant with sampler override + propagators override + additional metric exporters (M4b — OTel SDK
     * bridge) — for Arquillian harnesses that load a {@code ConfigurableSamplerProvider} and/or
     * {@code ConfigurablePropagatorProvider} OTel SPI from the WAR.
     *
     * @param overrideSampler     sampler to use for the tracer provider; if {@code null},
     *                            falls back to standard parsing of {@code OTEL_TRACES_SAMPLER}.
     * @param overridePropagators propagators to use; if {@code null}, falls back to
     *                            {@link W3CPropagators#get()} (W3C TraceContext + Baggage).
     * @param extraMetricExporters additional metric exporters, read with a short interval; may be {@code null}.
     */
    public static AutoConfiguredHumboldt configure(EnvConfig env,
                                                    List<SpanExporter> extraSpanExporters,
                                                    Sampler overrideSampler,
                                                    ContextPropagators overridePropagators,
                                                    List<io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter> extraMetricExporters) {
        Resource resource = buildResource(env);

        // MP Telemetry 2.2 §"Enabling OpenTelemetry support": by default the OpenTelemetry SDK is disabled.
        // The application must explicitly set OTEL_SDK_DISABLED=false to enable
        // export. Note: the native OTel SDK Java has the opposite default (enabled),
        // but for MP Telemetry conformance and TCK stability we align with the MP spec.
        boolean sdkDisabled = env.getBoolean("OTEL_SDK_DISABLED", true);
        if (sdkDisabled) {
            LOG.log(Level.INFO,
                    "Humboldt: SDK disabled (OTEL_SDK_DISABLED=true or unset, MP Telemetry 2.2 default)");
            // Providers built with no SpanProcessor/MetricReader/LogRecordProcessor
            // → the OTel API remains fully usable (Span.current(), Tracer.spanBuilder())
            //   but nothing is ever exported or accumulated in memory.
            return new AutoConfiguredHumboldt(
                    SdkTracerProvider.builder().setResource(resource).build(),
                    SdkMeterProvider.builder().setResource(resource).build(),
                    SdkLoggerProvider.builder().setResource(resource).build(),
                    overridePropagators != null ? overridePropagators : W3CPropagators.get(),
                    InMemoryExporters.NONE, List.of());
        }
        // The exporters that hold connections (the OTLP ones), released for a CRaC checkpoint.
        List<Releasable> releasables = new ArrayList<>();

        // --- Tracer ---
        String tracesExporter = knownName(env, "OTEL_TRACES_EXPORTER", OTLP, EXPORTERS);
        Sampler sampler = overrideSampler != null ? overrideSampler : parseSampler(env);
        InMemorySpanExporter inMemSpan = IN_MEMORY.equals(tracesExporter)
                ? InMemorySpanExporter.create() : null;
        SdkTracerProvider tracerProvider = buildTracerProvider(
                env, resource, sampler, tracesExporter, inMemSpan, extraSpanExporters, releasables);

        // --- Meter ---
        String metricsExporter = knownName(env, "OTEL_METRICS_EXPORTER", OTLP, EXPORTERS);
        InMemoryMetricExporter inMemMetric = IN_MEMORY.equals(metricsExporter)
                ? InMemoryMetricExporter.create() : null;
        SdkMeterProvider meterProvider =
                buildMeterProvider(env, resource, metricsExporter, inMemMetric, releasables,
                        extraMetricExporters == null ? List.of() : extraMetricExporters);

        // --- Logger ---
        String logsExporter = knownName(env, "OTEL_LOGS_EXPORTER", OTLP, EXPORTERS);
        InMemoryLogRecordExporter inMemLog = IN_MEMORY.equals(logsExporter)
                ? InMemoryLogRecordExporter.create() : null;
        SdkLoggerProvider loggerProvider =
                buildLoggerProvider(env, resource, logsExporter, inMemLog, releasables);

        ContextPropagators propagators = overridePropagators != null
                ? overridePropagators
                : W3CPropagators.get();

        LOG.log(Level.INFO,
                "Humboldt autoconfig : service.name={0}, traces={1}, metrics={2}, logs={3}, sampler={4}",
                resource.attributes().get(stringKey("service.name")),
                tracesExporter, metricsExporter, logsExporter, sampler.description());

        return new AutoConfiguredHumboldt(
                tracerProvider, meterProvider, loggerProvider, propagators,
                new InMemoryExporters(inMemSpan, inMemMetric, inMemLog), releasables);
    }

    /** Keeps {@code exporter} in {@code releasables} when it holds connections that a checkpoint must let go. */
    private static void keepIfReleasable(Object exporter, List<Releasable> releasables) {
        if (exporter instanceof Releasable releasable) {
            releasables.add(releasable);
        }
    }

    private static SdkTracerProvider buildTracerProvider(EnvConfig env, Resource resource, Sampler sampler,
            String tracesExporter, InMemorySpanExporter inMemSpan, List<SpanExporter> extraSpanExporters,
            List<Releasable> releasables) {
        SdkTracerProvider.Builder tpBuilder = SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(sampler);
        SpanExporter spanExporter = switch (tracesExporter) {
            case NONE -> null;
            case IN_MEMORY -> inMemSpan;
            case LOGGING -> LoggingSpanExporter.create();
            default -> buildOtlpSpanExporter(env);
        };
        keepIfReleasable(spanExporter, releasables);
        if (spanExporter != null) {
            SpanProcessor sp = IN_MEMORY.equals(tracesExporter)
                    ? SimpleSpanProcessor.create(spanExporter)
                    : BatchSpanProcessor.builder(spanExporter).build();
            tpBuilder.addSpanProcessor(sp);
        }
        for (SpanExporter extra : extraSpanExporters) {
            tpBuilder.addSpanProcessor(SimpleSpanProcessor.create(extra));
        }
        return tpBuilder.build();
    }

    private static SdkMeterProvider buildMeterProvider(EnvConfig env, Resource resource,
            String metricsExporter, InMemoryMetricExporter inMemMetric, List<Releasable> releasables,
            List<io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter> extraMetricExporters) {
        SdkMeterProvider.Builder mpBuilder = SdkMeterProvider.builder().setResource(resource);
        MetricExporter metricExporter = switch (metricsExporter) {
            case NONE -> null;
            case IN_MEMORY -> inMemMetric;
            case LOGGING -> io.vidocq.microprofile.humboldt.sdk.metric.export.LoggingMetricExporter.create();
            default -> buildOtlpMetricExporter(env);
        };
        keepIfReleasable(metricExporter, releasables);
        if (metricExporter != null) {
            mpBuilder.registerMetricReader(PeriodicMetricReader.builder(metricExporter)
                    .setInterval(metricExportInterval(env, metricsExporter))
                    .build());
        }
        // Extra MetricExporters (M4b — OTel SDK bridge via humboldt-tck) passed via the
        // the extraMetricExporters parameter. TCK case: InMemoryMetricExporter from the WAR.
        // Short interval to allow awaitility.until() in metric tests (10s timeout).
        for (var extra : extraMetricExporters) {
            mpBuilder.registerMetricReader(PeriodicMetricReader.builder(extra)
                    .setInterval(Duration.ofMillis(200))
                    .build());
        }
        SdkMeterProvider meterProvider = mpBuilder.build();

        // M4b — JVM metrics OTel SemConv 1.27+: binds Observable instruments
        // (memory, cpu, class, thread, gc) on the humboldt-runtime Meter. Conformant
        // with MP Telemetry 2.2 §"Required Metrics". Skipped if no exporter (none).
        if (metricExporter != null || !extraMetricExporters.isEmpty()) {
            try {
                JvmMetricsBinder.bindAll(meterProvider.get("io.vidocq.microprofile.humboldt.runtime.jvm"));
            } catch (RuntimeException _) {
                // If MXBean is unavailable (specific env), continue without crashing the boot.
            }
        }
        return meterProvider;
    }

    /**
     * OTEL_METRIC_EXPORT_INTERVAL (in ms) — default 60s per OTel spec; 3s for
     * MP Telemetry TCK to allow awaitility.until() to complete within 15s.
     * The in-memory exporter gets 60 minutes: tests flush explicitly.
     */
    private static Duration metricExportInterval(EnvConfig env, String metricsExporter) {
        long intervalMs = env.getLong("OTEL_METRIC_EXPORT_INTERVAL", -1L);
        if (IN_MEMORY.equals(metricsExporter)) {
            return Duration.ofMinutes(60); // explicit flush() in tests
        }
        return intervalMs > 0 ? Duration.ofMillis(intervalMs) : Duration.ofSeconds(60);
    }

    private static SdkLoggerProvider buildLoggerProvider(EnvConfig env, Resource resource,
            String logsExporter, InMemoryLogRecordExporter inMemLog, List<Releasable> releasables) {
        SdkLoggerProvider.Builder lpBuilder = SdkLoggerProvider.builder().setResource(resource);
        LogRecordExporter logExporter = switch (logsExporter) {
            case NONE -> null;
            case IN_MEMORY -> inMemLog;
            case LOGGING -> LoggingLogRecordExporter.create();
            default -> buildOtlpLogExporter(env);
        };
        keepIfReleasable(logExporter, releasables);
        if (logExporter != null) {
            // Simple processor for in-memory AND logging: output must be synchronous
            // so that tests (especially TCK JulTest) can read the file without
            // waiting for a deferred flush.
            boolean useSimple = IN_MEMORY.equals(logsExporter) || LOGGING.equals(logsExporter);
            LogRecordProcessor lp = useSimple
                    ? SimpleLogRecordProcessor.create(logExporter)
                    : BatchLogRecordProcessor.builder(logExporter).build();
            lpBuilder.addLogRecordProcessor(lp);
        }
        SdkLoggerProvider loggerProvider = lpBuilder.build();

        // JUL → OTel bridge: auto-installed on the root logger when the log pipeline
        // is in production mode (otlp or logging). Not in in-memory mode to avoid
        // runtime-internal logs polluting the InMemoryLogRecordExporter in tests.
        // The latest configuration wins: a bridge left by an earlier one is replaced (BUG-20261030-03).
        boolean installJulBridge = logExporter != null
                && !IN_MEMORY.equals(logsExporter)
                && !NONE.equals(logsExporter);
        if (installJulBridge) {
            installJulBridge(loggerProvider);
        }
        return loggerProvider;
    }

    private static Resource buildResource(EnvConfig env) {
        AttributesBuilder attrs = Attributes.builder();
        attrs.put(stringKey("service.name"), env.getOrDefault("OTEL_SERVICE_NAME", "humboldt"));
        env.get("OTEL_RESOURCE_ATTRIBUTES").ifPresent(raw -> {
            for (String pair : raw.split(",", -1)) {
                int idx = pair.indexOf('=');
                if (idx > 0) {
                    String k = pair.substring(0, idx).trim();
                    String v = pair.substring(idx + 1).trim();
                    if (!k.isEmpty()) attrs.put(stringKey(k), v);
                }
            }
        });
        return Resource.create(attrs.build());
    }

    /**
     * Installs {@link HumboldtJulHandler} on the root JUL logger to pipe
     * {@code java.util.logging} into the OTel humboldt pipeline, replacing the bridge an earlier configuration
     * installed: a second deployment in the JVM, or a hot reload, kept sending its records to the first one's logger
     * provider, already shut down (BUG-20261030-03).
     */
    static void installJulBridge(SdkLoggerProvider loggerProvider) {
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        for (java.util.logging.Handler existing : root.getHandlers()) {
            if (existing instanceof HumboldtJulHandler) {
                root.removeHandler(existing);
            }
        }
        HumboldtJulHandler bridge = new HumboldtJulHandler(loggerProvider);
        bridge.setLevel(java.util.logging.Level.ALL);
        root.addHandler(bridge);
    }

    private static Sampler parseSampler(EnvConfig env) {
        String name = knownName(env, "OTEL_TRACES_SAMPLER", PARENT_BASED_ALWAYS_ON, SAMPLERS);
        return switch (name) {
            case ALWAYS_ON -> Sampler.alwaysOn();
            case ALWAYS_OFF -> Sampler.alwaysOff();
            case TRACE_ID_RATIO -> Sampler.traceIdRatioBased(env.getDouble("OTEL_TRACES_SAMPLER_ARG", 1.0));
            case PARENT_BASED_ALWAYS_OFF -> Sampler.parentBased(Sampler.alwaysOff());
            case PARENT_BASED_TRACE_ID_RATIO -> Sampler.parentBased(
                    Sampler.traceIdRatioBased(env.getDouble("OTEL_TRACES_SAMPLER_ARG", 1.0)));
            default -> Sampler.parentBased(Sampler.alwaysOn());
        };
    }

    /**
     * The name {@code key} gives when it is one of {@code accepted}, else {@code defaultName}, with a warning when the
     * key names something else: OpenTelemetry, "SDK environment variables", an enum value that is not recognized
     * "MUST generate a warning" and the setting is ignored.
     */
    private static String knownName(EnvConfig env, String key, String defaultName, List<String> accepted) {
        String name = env.getOrDefault(key, defaultName);
        if (accepted.contains(name)) {
            return name;
        }
        LOG.log(Level.WARNING, named(key) + ": unknown value '" + name + "', ignored: " + defaultName
                + " applies. Accepted values: " + String.join(", ", accepted));
        return defaultName;
    }

    private static SpanExporter buildOtlpSpanExporter(EnvConfig env) {
        OtlpTarget target = otlpTarget(env, "TRACES", "/v1/traces");
        if (target.protocol() == OtlpProtocol.GRPC) {
            try {
                return OtlpGrpcExporters.span(target);
            } catch (NoClassDefFoundError e) {
                throw grpcExporterMissing(target, e);
            }
        }
        return http(OtlpHttpSpanExporter.builder(), target).build();
    }

    /**
     * Sets the endpoint, the protocol, the timeout and the headers of {@code target} on {@code builder}.
     *
     * @throws IllegalArgumentException naming the key, for an endpoint that is not an http or https URL or a header the
     *                                  HTTP client refuses
     */
    private static <B extends OtlpHttpExporterBuilder<B>> B http(B builder, OtlpTarget target) {
        try {
            builder.setEndpoint(target.endpoint());
        } catch (IllegalArgumentException e) {
            throw endpointRefused(target, e);
        }
        builder.setProtocol(target.protocol()).setRequestTimeout(target.timeout());
        for (Map.Entry<String, String> header : target.headers()) {
            try {
                builder.addHeader(header.getKey(), header.getValue());
            } catch (IllegalArgumentException e) {
                // The builder's message quotes no value, and a name only when it is a valid one.
                throw new IllegalArgumentException(named(OTLP_HEADERS) + ": " + e.getMessage(), e);
            }
        }
        return builder;
    }

    /**
     * The start failure for the endpoint of {@code target}, which a builder refused: it names the key and repeats the
     * builder's message, which names no more of the endpoint than its scheme, host and port.
     */
    static IllegalArgumentException endpointRefused(OtlpTarget target, IllegalArgumentException refusal) {
        return new IllegalArgumentException(named(target.endpointKey()) + ": " + refusal.getMessage(), refusal);
    }

    private static MetricExporter buildOtlpMetricExporter(EnvConfig env) {
        OtlpTarget target = otlpTarget(env, "METRICS", "/v1/metrics");
        if (target.protocol() == OtlpProtocol.GRPC) {
            try {
                return OtlpGrpcExporters.metric(target);
            } catch (NoClassDefFoundError e) {
                throw grpcExporterMissing(target, e);
            }
        }
        return http(OtlpHttpMetricExporter.builder(), target).build();
    }

    private static LogRecordExporter buildOtlpLogExporter(EnvConfig env) {
        OtlpTarget target = otlpTarget(env, "LOGS", "/v1/logs");
        if (target.protocol() == OtlpProtocol.GRPC) {
            try {
                return OtlpGrpcExporters.log(target);
            } catch (NoClassDefFoundError e) {
                throw grpcExporterMissing(target, e);
            }
        }
        return http(OtlpHttpLogExporter.builder(), target).build();
    }

    /**
     * Where and how a signal exports over OTLP: its protocol, endpoint, headers and timeout, each from the
     * signal-specific key when set ({@code OTEL_EXPORTER_OTLP_<SIGNAL>_*}), otherwise from the general one.
     */
    private static OtlpTarget otlpTarget(EnvConfig env, String signal, String signalPath) {
        String prefix = "OTEL_EXPORTER_OTLP_" + signal;
        String protocolKey = signalOrGeneral(env, prefix + "_PROTOCOL", "OTEL_EXPORTER_OTLP_PROTOCOL");
        OtlpProtocol protocol = otlpProtocol(env, protocolKey);
        String endpointKey = signalOrGeneral(env, prefix + "_ENDPOINT", OTLP_ENDPOINT);
        return new OtlpTarget(protocolKey, protocol, endpointKey,
                otlpEndpoint(env, protocol, prefix + "_ENDPOINT", signalPath), otlpHeaders(env),
                otlpTimeout(env, signalOrGeneral(env, prefix + "_TIMEOUT", "OTEL_EXPORTER_OTLP_TIMEOUT")));
    }

    /** {@code signalKey} if it is set, otherwise {@code generalKey}. */
    private static String signalOrGeneral(EnvConfig env, String signalKey, String generalKey) {
        return env.get(signalKey).isPresent() ? signalKey : generalKey;
    }

    /**
     * The endpoint of a signal, as the OpenTelemetry SDK resolves it: the signal-specific endpoint if set, as it is;
     * otherwise, over OTLP/HTTP, the signal path relative to {@code OTEL_EXPORTER_OTLP_ENDPOINT} (or
     * {@code http://localhost:4318}), with or without a final slash, and over gRPC {@code OTEL_EXPORTER_OTLP_ENDPOINT} (or {@code http://localhost:4317}) as it is, since the
     * path of a gRPC call is its service method.
     */
    static String otlpEndpoint(EnvConfig env, OtlpProtocol protocol, String signalEndpointKey, String signalPath) {
        if (protocol == OtlpProtocol.GRPC) {
            return env.getOrDefault(signalEndpointKey,
                    env.getOrDefault(OTLP_ENDPOINT, DEFAULT_GRPC_ENDPOINT));
        }
        String base = env.getOrDefault(OTLP_ENDPOINT, DEFAULT_ENDPOINT);
        return env.getOrDefault(signalEndpointKey,
                (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + signalPath);
    }

    /**
     * The protocol {@code key} names, {@code http/protobuf} when it is not set.
     *
     * @throws IllegalArgumentException naming the key, for an unknown value
     */
    private static OtlpProtocol otlpProtocol(EnvConfig env, String key) {
        return env.get(key).map(value -> {
            try {
                return OtlpProtocol.fromConfigValue(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(named(key) + ": " + e.getMessage(), e);
            }
        }).orElse(OtlpProtocol.HTTP_PROTOBUF);
    }

    /**
     * The timeout {@code key} names, in milliseconds as in the OpenTelemetry SDK; 10 s when it is not set.
     *
     * @throws IllegalArgumentException naming the key, for a value that is not a positive number of milliseconds
     */
    private static Duration otlpTimeout(EnvConfig env, String key) {
        return env.get(key).map(value -> {
            long millis;
            try {
                millis = Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(named(key) + ": '" + value + "' is not a number of milliseconds",
                        e);
            }
            if (millis <= 0) {
                throw new IllegalArgumentException(named(key) + ": the timeout must be positive, not " + value);
            }
            return Duration.ofMillis(millis);
        }).orElse(DEFAULT_OTLP_TIMEOUT);
    }

    /** The {@code key=value} pairs of {@code OTEL_EXPORTER_OTLP_HEADERS}, comma-separated; malformed ones skipped. */
    private static List<Map.Entry<String, String>> otlpHeaders(EnvConfig env) {
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        env.get(OTLP_HEADERS).ifPresent(raw ->
            Arrays.stream(raw.split(",")).forEach(pair -> {
                int idx = pair.indexOf('=');
                if (idx > 0) {
                    headers.add(Map.entry(pair.substring(0, idx).trim(), pair.substring(idx + 1).trim()));
                }
            }));
        return List.copyOf(headers);
    }

    /** {@code KEY (key.as.property)}, how an error names a configuration key. */
    static String named(String key) {
        return key + " (" + EnvConfig.envToProp(key) + ")";
    }

    /**
     * The start failure when a signal exports over gRPC and {@code humboldt-exporter-otlp-grpc} is not there, or not
     * in the module graph.
     */
    private static IllegalStateException grpcExporterMissing(OtlpTarget target, NoClassDefFoundError e) {
        return new IllegalStateException(named(target.protocolKey()) + " is grpc, and OTLP over gRPC needs"
                + " io.vidocq.microprofile.humboldt:humboldt-exporter-otlp-grpc (Java module io.vidocq.microprofile.humboldt.exporter.otlp.grpc),"
                + " which the application does not have: add it (the Vidocq Telemetry extension brings it; on the"
                + " module path, a module of the application requires it, or --add-modules names it), or set the"
                + " protocol to http/protobuf and the endpoint to the collector's OTLP/HTTP port, 4318 by default", e);
    }
}

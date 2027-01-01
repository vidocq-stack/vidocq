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

import io.vidocq.runtime.spi.ContainerCustomizer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.vidocq.microprofile.humboldt.otel.interop.OtelSpiAutoConfiguration;
import io.vidocq.microprofile.humboldt.runtime.AutoConfiguredHumboldt;
import io.vidocq.microprofile.humboldt.runtime.EnvConfig;
import io.vidocq.microprofile.humboldt.runtime.HumboldtAutoConfigure;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.Suspendable;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.LaunchMode;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;

/**
 * Vidocq Runtime extension which connects Humboldt (MicroProfile Telemetry 2.2) to the
 * Vidocq life cycle.
 *
 * <p>Priority <b>100</b> — starts BEFORE application extensions (cassini=500,
 * cyrano, mansart, etc.) so that {@code GlobalOpenTelemetry} is set and
 * ready to receive spans from the first call.</p>
 *
 * <h3>Configuration</h3>
 * <p>Reads all standard OTel env vars via {@link VidocqConfig}:</p>
 * <ul>
 *   <li>{@code OTEL_SERVICE_NAME} — default {@code "vidocq-app"}</li>
 *   <li>{@code OTEL_RESOURCE_ATTRIBUTES} — {@code k=v} pairs separated by commas</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_ENDPOINT} — default {@code http://localhost:4318}</li>
 *   <li>{@code OTEL_TRACES_EXPORTER} / {@code _METRICS_EXPORTER} / {@code _LOGS_EXPORTER}
 *       ∈ {@code otlp | none | in-memory | logging}</li>
 *   <li>{@code OTEL_TRACES_SAMPLER} + {@code _ARG} (see {@code humboldt-runtime})</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_HEADERS} — auth Bearer, etc.</li>
 * </ul>
 *
 * <h3>Deactivation</h3>
 * <p>{@code MP_TELEMETRY_SDK_DISABLED=true} → the extension log a message and
 * does not install anything (useful for tests that want to force an OpenTelemetry
 * custom via {@code GlobalOpenTelemetry.set} manual).</p>
 *
 * <h3>Tests</h3>
 * <p>In a test launch, no collector runs: a signal that only the application's files send over OTLP is not exported,
 * and the start says so. A test that names the endpoint itself, in its properties, a system property or the
 * environment, exports to it ({@link TestLaunchExport}, BUG-20270101-51).</p>
 *
 * <h3>Checkpoint and restore</h3>
 * <p>{@link Suspendable}: the OTLP exporters keep their connections to the collector, which a CRaC checkpoint refuses.
 * {@link #suspend()} exports what is queued and lets them go, {@link #resume()} takes them back; the SDK, its
 * providers and the {@code GlobalOpenTelemetry} instance stay the same objects (BUG-20261105-03).</p>
 */
public final class HumboldtExtension implements VidocqExtension, Suspendable {

    private static final Logger LOG = System.getLogger(HumboldtExtension.class.getName());

    private VidocqConfig cfg;
    private AutoConfiguredHumboldt humboldt;
    private boolean disabled;
    /** Whether this boot put {@link #humboldt} in {@code GlobalOpenTelemetry}: then its stop takes it out. */
    private boolean installedGlobally;

    @Override
    public String name() {
        return "humboldt-telemetry";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public void configure(VidocqConfig config) {
        this.cfg = config;
        this.disabled = "true".equalsIgnoreCase(
                config.getValue("MP_TELEMETRY_SDK_DISABLED").orElse("false"));
    }

    @Override
    public void beforeStart(ContainerCustomizer container) {
        if (disabled) {
            LOG.log(Level.INFO,
                    "Humboldt disabled via MP_TELEMETRY_SDK_DISABLED=true - "
                            + "GlobalOpenTelemetry will not be installed");
            return;
        }
        // The holder bean is registered now; the SDK instance is built in
        // onStart — OTel SPI providers may resolve their collaborators through
        // CDI.current() (the MP Telemetry TCK's InMemorySpanExporterProvider
        // does), which requires the container to be up.
        // A bean of the runtime, created by a plain constructor call: the extensions the build froze stay frozen
        // whether the SDK is enabled or not (Vidocq/vauban#288).
        container.addHostBean(HumboldtHolder.class, HumboldtHolder::new);
    }

    @Override
    public void onStart(ExtensionContext context) {
        if (disabled) {
            return;
        }
        Map<String, String> otelEnv = bridgeFromVidocqConfig(cfg::getValue);
        // No collector runs for the tests: what only the application's files send over OTLP is not sent
        // (BUG-20270101-51).
        List<String> notExported = context != null && context.launchMode() == LaunchMode.TEST
                ? TestLaunchExport.turnOffThePackagedCollector(otelEnv, TestLaunchExport.explicitIn(cfg))
                : List.of();
        // Discover OTel SDK autoconfigure SPI providers (span/metric exporters,
        // samplers, propagators, resources, customizers) on the deployment's TCCL
        // and bridge them to the Humboldt SDK. This is how the MP Telemetry TCK
        // (and any OTel-SDK-aware deployment) plugs its in-memory exporters in.
        OtelSpiAutoConfiguration.Result spi = OtelSpiAutoConfiguration.discover(
                otelEnv, Thread.currentThread().getContextClassLoader());
        EnvConfig env = EnvConfig.of(spi.env(), Map.of());
        humboldt = HumboldtAutoConfigure.configure(
                env,
                spi.extraSpanExporters(),
                spi.samplerOverride(),
                spi.propagatorsOverride(),
                spi.extraMetricExporters());

        // Apps/tests can @Inject AutoConfiguredHumboldt through the holder bean.
        HumboldtHolder.publish(humboldt);

        installedGlobally = installGlobal(humboldt, env.getOrDefault("OTEL_SERVICE_NAME", "vidocq-app"));
        // Disabled, the default of MicroProfile Telemetry, the SDK exports nothing: HumboldtAutoConfigure has said so.
        if (!env.getBoolean("OTEL_SDK_DISABLED", true)) {
            LOG.log(Level.INFO,
                    "Humboldt ready: traces/metrics/logs pipeline active (propagators={0})",
                    humboldt.getPropagators().getTextMapPropagator().fields());
            if (!notExported.isEmpty()) {
                LOG.log(Level.INFO, "Humboldt, test launch: " + String.join(", ", notExported)
                        + " not exported over OTLP, as no collector runs for the tests and only the application's"
                        + " files name one. To export from a test, set otel.exporter.otlp.endpoint in its properties,"
                        + " as a system property or in the environment");
            }
        }
    }

    @Override
    public void onStop() {
        if (humboldt == null) return;
        LOG.log(Level.INFO, "Shutting down Humboldt - flushing spans/metrics/logs");
        humboldt.flush().join(5, TimeUnit.SECONDS);
        humboldt.shutdown().join(5, TimeUnit.SECONDS);
        HumboldtHolder.publish(null);
        releaseIfInstalled();
    }

    /**
     * Exports what the processors and readers hold, then lets the OTLP exporters' connections go, for a checkpoint.
     * Until {@link #resume()}, an export fails at once and its data is dropped, with a warning.
     */
    @Override
    public void suspend() {
        if (humboldt != null) {
            humboldt.release();
        }
    }

    /** Takes the OTLP exporters' connections back after the restore. */
    @Override
    public void resume() {
        if (humboldt != null) {
            humboldt.reopen();
        }
    }

    // package-private for the unit test.
    void humboldt(AutoConfiguredHumboldt humboldt) {
        this.humboldt = humboldt;
    }

    /** Frees {@code GlobalOpenTelemetry} when this boot took it, once. */
    // package-private for the unit test.
    void releaseIfInstalled() {
        if (installedGlobally) {
            releaseGlobal();
            installedGlobally = false;
        }
    }

    // package-private for the unit test.
    void installedGlobally(boolean installed) {
        this.installedGlobally = installed;
    }

    /**
     * Installs {@code otel} as {@code GlobalOpenTelemetry}, which can be set once per JVM. A boot after a stop of
     * this extension finds it free (the stop releases it, see {@link #releaseGlobal}), as a hot reload of
     * {@code vidocq dev} does; one that finds it taken, by a boot of an older runtime or by another component,
     * replaces it and says so.
     *
     * @return whether {@code otel} is the global instance, so that this extension has to release it
     */
    // package-private for the unit test.
    static boolean installGlobal(OpenTelemetry otel, String serviceName) {
        try {
            GlobalOpenTelemetry.set(otel);
            LOG.log(Level.INFO, "Humboldt installed as GlobalOpenTelemetry (service.name=" + serviceName + ")");
            return true;
        } catch (IllegalStateException _) {
            try {
                GlobalOpenTelemetry.resetForTest();
                GlobalOpenTelemetry.set(otel);
                LOG.log(Level.WARNING,
                        "GlobalOpenTelemetry was already set (previous boot in this JVM) - "
                                + "replaced it with this Humboldt instance");
                return true;
            } catch (IllegalStateException _) {
                LOG.log(Level.WARNING,
                        "GlobalOpenTelemetry is already set by another component - "
                                + "Humboldt remains active as a local SDK but will not be the global one");
                return false;
            }
        }
    }

    /**
     * Frees {@code GlobalOpenTelemetry} for the next boot of this JVM. OpenTelemetry names the only way to do it
     * {@code resetForTest}; a runtime that boots again in the same JVM (a hot reload, a test deployment) is why it
     * is used here.
     */
    // package-private for the unit test.
    static void releaseGlobal() {
        GlobalOpenTelemetry.resetForTest();
    }

    /**
     * Bridge Vidocq → OTel env map — OTel keys are resolved via
     * {@link VidocqConfig} (which consults system properties + env vars +
     * vidocq.properties) rather than via {@code System.getenv()} directly.
     *
     * <p>The property form ({@code otel.traces.exporter}) decides: the Vidocq
     * configuration answers it with the system property, then the environment
     * variable {@code OTEL_TRACES_EXPORTER}, then the files, the order of
     * MicroProfile Config ("Default ConfigSources"), by which MicroProfile
     * Telemetry configures OpenTelemetry. The env form is read when the property
     * form has no value, for a file that uses it. The result is a single env-form
     * map consumable by both
     * {@link OtelSpiAutoConfiguration#discover(Map, ClassLoader)} and
     * {@link EnvConfig#of(Map, Map)}.</p>
     */
    static Map<String, String> bridgeFromVidocqConfig(Function<String, Optional<String>> cfg) {
        Map<String, String> env = new LinkedHashMap<>();
        // MP Telemetry §Configuration: every otel.* key is read through
        // MicroProfile Config when an implementation is assembled — including
        // the application's own microprofile-config.properties, which never
        // reaches System.getProperties(). Lowest precedence here; MP Config's
        // internal ordering already ranks system properties above files.
        bridgeFromMpConfig(env);
        // Arbitrary otel.* system properties next: OTel SPI providers may
        // consult application-defined keys (the MP Telemetry TCK's
        // TestResourceProvider reads otel.test.*), and OTel semantics accept
        // any otel.* property — also the only source when MP Config is absent.
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("otel.")) {
                env.put(name.toUpperCase(Locale.ROOT).replace('.', '_'),
                        System.getProperty(name));
            }
        }
        for (String key : OTEL_KEYS_TO_BRIDGE) {
            String propKey = key.toLowerCase(Locale.ROOT).replace('_', '.');
            cfg.apply(propKey).or(() -> cfg.apply(key)).ifPresent(v -> env.put(key, v));
        }
        return env;
    }

    /**
     * Bridges every {@code otel.*} property visible to MicroProfile Config into
     * the env-form map: through the Config API when the runtime assembles it
     * ({@code requires static}), else through {@link #bridgeFromMpConfigByReflection}
     * as before (BUG-20261102-02).
     */
    static void bridgeFromMpConfig(Map<String, String> env) {
        try {
            MpConfigBridge.bridge(env);
            return;
        } catch (RuntimeException | LinkageError _) {
            // The Config module is not in the runtime, or answers no Config: the reflective reading decides.
        }
        bridgeFromMpConfigByReflection(env);
    }

    /**
     * Bridges every {@code otel.*} property visible to MicroProfile Config
     * (context class loader) into the env-form map. Reflective so the
     * extension keeps working on runtimes assembled without a Config
     * implementation — system properties and env vars remain the sources then.
     */
    private static void bridgeFromMpConfigByReflection(Map<String, String> env) {
        try {
            ClassLoader tccl = Thread.currentThread().getContextClassLoader();
            ClassLoader loader = tccl != null ? tccl : HumboldtExtension.class.getClassLoader();
            Class<?> providerClass = Class.forName(
                    "org.eclipse.microprofile.config.ConfigProvider", true, loader);
            Class<?> configClass = Class.forName(
                    "org.eclipse.microprofile.config.Config", true, loader);
            Object config = providerClass.getMethod("getConfig").invoke(null);
            @SuppressWarnings("unchecked")
            Iterable<String> names = (Iterable<String>) configClass
                    .getMethod("getPropertyNames").invoke(config);
            var getOptionalValue = configClass.getMethod("getOptionalValue", String.class, Class.class);
            for (String name : names) {
                if (!name.startsWith("otel.")) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                var value = (java.util.Optional<String>) getOptionalValue.invoke(config, name, String.class);
                // a reflective call into a foreign Config may still answer null: read it as empty
                java.util.Objects.requireNonNullElse(value, java.util.Optional.<String>empty()).ifPresent(v -> env.put(
                        name.toUpperCase(Locale.ROOT).replace('.', '_'), v));
            }
        } catch (ReflectiveOperationException | RuntimeException _) {
            // MP Config absent from the assembled runtime — not an error.
        }
    }

    /** Standard OTel/MP-Telemetry keys recognized by Humboldt autoconfig. */
    private static final String[] OTEL_KEYS_TO_BRIDGE = {
            "OTEL_SERVICE_NAME",
            "OTEL_RESOURCE_ATTRIBUTES",
            "OTEL_EXPORTER_OTLP_ENDPOINT",
            "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
            "OTEL_EXPORTER_OTLP_METRICS_ENDPOINT",
            "OTEL_EXPORTER_OTLP_LOGS_ENDPOINT",
            "OTEL_EXPORTER_OTLP_HEADERS",
            // OTLP protocol: http/protobuf, http/json or grpc, general then per signal.
            "OTEL_EXPORTER_OTLP_PROTOCOL",
            "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL",
            "OTEL_EXPORTER_OTLP_METRICS_PROTOCOL",
            "OTEL_EXPORTER_OTLP_LOGS_PROTOCOL",
            // OTLP timeout in milliseconds (HTTP request timeout, gRPC deadline), general then per signal.
            "OTEL_EXPORTER_OTLP_TIMEOUT",
            "OTEL_EXPORTER_OTLP_TRACES_TIMEOUT",
            "OTEL_EXPORTER_OTLP_METRICS_TIMEOUT",
            "OTEL_EXPORTER_OTLP_LOGS_TIMEOUT",
            "OTEL_TRACES_EXPORTER",
            "OTEL_METRICS_EXPORTER",
            "OTEL_LOGS_EXPORTER",
            "OTEL_TRACES_SAMPLER",
            "OTEL_TRACES_SAMPLER_ARG",
            // Propagator selection (tracecontext, baggage, b3, b3multi, jaeger or an
            // SPI-provided name) — consumed by OtelSpiAutoConfiguration + Humboldt.
            "OTEL_PROPAGATORS",
            // MP Telemetry §3.3 alias for OTEL_PROPAGATORS.
            "MP_TELEMETRY_PROPAGATORS",
            // Metric reader flush interval (e.g. the TCK shortens it for assertions).
            "OTEL_METRIC_EXPORT_INTERVAL",
            "MP_TELEMETRY_SDK_DISABLED",
            // OTEL_SDK_DISABLED gates the whole SDK in HumboldtAutoConfigure
            // (env.getBoolean("OTEL_SDK_DISABLED", true) — disabled by default per
            // MP Telemetry 2.2). Without bridging it, the SDK could never be enabled
            // through VidocqConfig and always booted as a no-op.
            "OTEL_SDK_DISABLED",
    };
}

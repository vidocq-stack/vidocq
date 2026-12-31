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

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.vidocq.microprofile.humboldt.otel.interop.OtelSpiAutoConfiguration;
import io.vidocq.microprofile.humboldt.runtime.AutoConfiguredHumboldt;
import io.vidocq.microprofile.humboldt.runtime.EnvConfig;
import io.vidocq.microprofile.humboldt.runtime.HumboldtAutoConfigure;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Without {@code otel.traces.sampler}, a Vidocq application samples as OpenTelemetry does by default,
 * {@code parentbased_always_on}: a trace its caller decided not to sample is not sampled here either
 * (BUG-20261205-67).
 */
class DefaultSamplerTest {

    private static Context calledBy(TraceFlags flags) {
        return Context.root().with(Span.wrap(SpanContext.createFromRemoteParent(
                "0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", flags, TraceState.getDefault())));
    }

    private static boolean sampled(Tracer tracer, Context parent) {
        Span span = tracer.spanBuilder("order").setParent(parent).startSpan();
        span.end();
        return span.getSpanContext().isSampled();
    }

    @Test
    void theDecisionOfTheCallerIsFollowed() {
        Map<String, String> properties = Map.of("otel.sdk.disabled", "false", "otel.traces.exporter", "none",
                "otel.metrics.exporter", "none", "otel.logs.exporter", "none");
        Map<String, String> env = OtelSpiAutoConfiguration.discover(
                HumboldtExtension.bridgeFromVidocqConfig(key -> Optional.ofNullable(properties.get(key))),
                getClass().getClassLoader()).env();

        try (AutoConfiguredHumboldt humboldt = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            Tracer tracer = humboldt.getTracerProvider().get("shop");
            assertFalse(sampled(tracer, calledBy(TraceFlags.getDefault())), "the caller did not sample");
            assertTrue(sampled(tracer, calledBy(TraceFlags.getSampled())), "the caller samples");
            assertTrue(sampled(tracer, Context.root()), "a trace that starts here");
        }
    }
}

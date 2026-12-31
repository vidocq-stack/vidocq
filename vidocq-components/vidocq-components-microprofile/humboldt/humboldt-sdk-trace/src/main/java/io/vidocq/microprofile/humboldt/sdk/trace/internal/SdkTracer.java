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
package io.vidocq.microprofile.humboldt.sdk.trace.internal;

import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.IdGenerator;
import io.vidocq.microprofile.humboldt.sdk.common.Resource;
import io.vidocq.microprofile.humboldt.sdk.common.InstrumentationScope;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;

import java.util.List;

/**
 * Humboldt tracer — internal facade between the public
 * {@link io.opentelemetry.api.trace.Tracer} API and the SDK pipeline
 * (sampler + processors + exporter).
 */
public final class SdkTracer implements Tracer {

    private final TracerSharedState shared;
    private final Sampler sampler;
    private final IdGenerator idGenerator;

    public SdkTracer(
            InstrumentationScope scope,
            Resource resource,
            Sampler sampler,
            IdGenerator idGenerator,
            Clock clock,
            List<SpanProcessor> processors) {
        this.shared = new TracerSharedState(resource, scope, clock, processors);
        this.sampler = sampler;
        this.idGenerator = idGenerator;
    }

    @Override
    public SpanBuilder spanBuilder(String spanName) {
        String safeName = (spanName == null || spanName.isEmpty()) ? "<unnamed>" : spanName;
        return new SdkSpanBuilder(safeName, shared, sampler, idGenerator);
    }
}

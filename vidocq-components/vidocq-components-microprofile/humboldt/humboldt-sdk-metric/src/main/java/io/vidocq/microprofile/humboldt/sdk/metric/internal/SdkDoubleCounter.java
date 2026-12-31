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
package io.vidocq.microprofile.humboldt.sdk.metric.internal;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.context.Context;
import io.vidocq.microprofile.humboldt.sdk.metric.aggregation.DoubleSumAggregator;

/** Double-typed monotonic counter (ignores negative values, aligned with the OTel spec). */
public final class SdkDoubleCounter implements DoubleCounter {

    private final DoubleSumAggregator aggregator;

    SdkDoubleCounter(DoubleSumAggregator aggregator) { this.aggregator = aggregator; }

    @Override public void add(double value) { add(value, Attributes.empty()); }

    @Override
    public void add(double value, Attributes attributes) {
        if (value < 0d || Double.isNaN(value)) return; // monotonic + reject NaN
        aggregator.recordDouble(value, attributes != null ? attributes : Attributes.empty());
    }

    @Override
    public void add(double value, Attributes attributes, Context context) { add(value, attributes); }
}

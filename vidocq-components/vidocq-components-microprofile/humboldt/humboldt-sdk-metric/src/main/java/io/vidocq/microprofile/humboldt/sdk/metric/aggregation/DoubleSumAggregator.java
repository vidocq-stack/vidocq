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
package io.vidocq.microprofile.humboldt.sdk.metric.aggregation;

import io.opentelemetry.api.common.Attributes;
import io.vidocq.microprofile.humboldt.sdk.metric.data.DoublePointData;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * Cumulative Sum aggregation for DoubleCounter / DoubleUpDownCounter.
 *
 * <p>Storage: {@link ConcurrentHashMap} keyed by {@link Attributes}; each value
 * is a {@link DoubleAdder} to minimize contention under concurrent writes.</p>
 */
public final class DoubleSumAggregator implements Aggregator<DoublePointData> {

    private final ConcurrentHashMap<Attributes, DoubleAdder> adders = new ConcurrentHashMap<>();

    @Override
    public void recordDouble(double value, Attributes attributes) {
        Attributes key = attributes != null ? attributes : Attributes.empty();
        adders.computeIfAbsent(key, k -> new DoubleAdder()).add(value);
    }

    @Override
    public List<DoublePointData> collect(long startEpochNanos, long epochNanos) {
        List<DoublePointData> out = new ArrayList<>(adders.size());
        adders.forEach((attrs, adder) ->
                out.add(new DoublePointData(startEpochNanos, epochNanos, attrs, adder.sum())));
        return List.copyOf(out);
    }
}

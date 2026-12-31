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
/**
 * Pure Java 25 implementations of the MicroProfile Metrics 5.1.1 metrics — no CDI dependency.
 *
 * <p>Planned components (see ROADMAP.md M1-M6) :</p>
 * <ul>
 *   <li>{@code CounterImpl} — incremental counter via {@code LongAdder}.</li>
 *   <li>{@code GaugeImpl} — instant value via {@code MethodHandle} resolved at startup.</li>
 *   <li>{@code HistogramImpl} — exact count, sum, max and buckets; percentiles of a bounded sample of recent values.</li>
 *   <li>{@code TimerImpl} — call duration via {@code System.nanoTime()} + {@code HistogramImpl}.</li>
 *   <li>{@code MetricRegistryImpl} — thread-safe registry by scope ({@code ConcurrentHashMap}).</li>
 *   <li>{@code OpenMetricsFormatter} — Prometheus text 0.0.4 format serialization.</li>
 *   <li>{@code JsonMetricsFormatter} — JSON serialization in MP Metrics spec §3.2 format.</li>
 *   <li>{@code BaseMetricsRegistrar} — mandatory JVM metrics (GC, threads, heap, uptime).</li>
 * </ul>
 */
module io.vidocq.microprofile.dirac.core {
    requires transitive io.vidocq.microprofile.dirac.api;
    // BaseMetricsRegistrar reads the JVM MXBeans (GC, threads, heap, uptime) for the BASE registry.
    requires java.management;
    // MetricsConfig reads the mp.metrics.* keys through MicroProfile Config when it is present.
    requires static org.eclipse.microprofile.config;

    exports io.vidocq.microprofile.dirac.internal to io.vidocq.microprofile.dirac.cdi.vauban, io.vidocq.microprofile.dirac.rest;
}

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
package io.vidocq.microprofile.dirac.internal;

import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MicroProfile Metrics 5.1.1, "Base Metrics": the name, type, unit, tags and description of each base metric.
 */
class BaseMetricsRegistrarTest {

    private static final List<String> GAUGES_WITHOUT_UNIT = List.of(
            "thread.count", "thread.daemon.count", "thread.max.count", "classloader.loadedClasses.count",
            "cpu.availableProcessors", "cpu.systemLoadAverage");
    private static final List<String> GAUGES_IN_BYTES = List.of(
            "memory.usedHeap", "memory.committedHeap", "memory.maxHeap");
    private static final List<String> COUNTERS = List.of(
            "classloader.loadedClasses.total", "classloader.unloadedClasses.total");

    @Test
    void registersTheGaugesOfTheSpecificationWithTheirUnits() {
        var registry = registered();

        assertAll(GAUGES_WITHOUT_UNIT.stream().map(name -> () -> assertGauge(registry, name, MetricUnits.NONE)));
        assertAll(GAUGES_IN_BYTES.stream().map(name -> () -> assertGauge(registry, name, MetricUnits.BYTES)));
        assertGauge(registry, "jvm.uptime", MetricUnits.SECONDS);
    }

    @Test
    void registersTheClassLoadingTotalsAsCounters() {
        var registry = registered();

        assertAll(COUNTERS.stream().map(name -> () -> {
            assertNotNull(registry.getCounter(new MetricID(name)), name + " is not a counter");
            assertEquals(MetricUnits.NONE, registry.getMetadata(name).getUnit(), name);
        }));
    }

    @Test
    void theNamesOfEarlierVersionsAreGone() {
        Set<String> names = registered().getNames();

        assertFalse(names.contains("classloader.loadedClasses"), names::toString);
        assertFalse(names.contains("classloader.unloadedClasses"), names::toString);
    }

    @Test
    void everyBaseMetricCarriesTheDescriptionOfTheSpecification() {
        var registry = registered();

        assertAll(registry.getNames().stream().map(name -> () -> {
            var description = registry.getMetadata(name).getDescription();
            assertTrue(description != null && !description.isBlank(), name + " has no description");
        }));
        assertEquals("Displays the time elapsed since the start of the Java virtual machine in seconds.",
                registry.getMetadata("jvm.uptime").getDescription());
        assertEquals("Displays the total number of classes that have been loaded since the Java virtual machine "
                        + "has started execution.",
                registry.getMetadata("classloader.loadedClasses.total").getDescription());
    }

    @Test
    void registersOneGcCountAndOneGcTimePerCollectorTaggedWithItsName() {
        var registry = registered();
        var collectors = ManagementFactory.getGarbageCollectorMXBeans();

        assertFalse(collectors.isEmpty());
        for (GarbageCollectorMXBean collector : collectors) {
            var name = new Tag("name", collector.getName());
            assertNotNull(registry.getCounter(new MetricID("gc.total", name)), "gc.total of " + collector.getName());
            assertNotNull(registry.getGauge(new MetricID("gc.time", name)), "gc.time of " + collector.getName());
        }
        assertEquals(collectors.size(), idsNamed(registry, "gc.total"));
        assertEquals(collectors.size(), idsNamed(registry, "gc.time"));
        assertEquals(MetricUnits.NONE, registry.getMetadata("gc.total").getUnit());
        assertEquals(MetricUnits.SECONDS, registry.getMetadata("gc.time").getUnit());
    }

    @Test
    void gcTotalIsTheCollectionCountOfItsCollector() {
        var registry = registered();

        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            var before = collector.getCollectionCount();
            var value = registry.getCounter(new MetricID("gc.total", new Tag("name", collector.getName()))).getCount();
            var after = collector.getCollectionCount();
            assertTrue(before <= value && value <= after,
                    collector.getName() + ": " + before + " <= " + value + " <= " + after);
        }
    }

    @Test
    void gcTimeIsTheCollectionTimeOfItsCollectorInSeconds() {
        var registry = registered();

        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            var before = collector.getCollectionTime();
            var value = gaugeValue(registry, new MetricID("gc.time", new Tag("name", collector.getName())));
            var after = collector.getCollectionTime();
            assertBetween(before / 1000.0, value, after / 1000.0, "gc.time of " + collector.getName());
        }
    }

    @Test
    void jvmUptimeIsTheRuntimeUptimeInSeconds() {
        var registry = registered();
        var runtime = ManagementFactory.getRuntimeMXBean();

        var before = runtime.getUptime();
        var value = gaugeValue(registry, new MetricID("jvm.uptime"));
        var after = runtime.getUptime();

        assertTrue(after > 0, "uptime " + after);
        assertBetween(before / 1000.0, value, after / 1000.0, "jvm.uptime");
    }

    @Test
    void classLoadingTotalsReadTheClassLoadingBean() {
        var registry = registered();
        var classLoading = ManagementFactory.getClassLoadingMXBean();

        var loadedBefore = classLoading.getTotalLoadedClassCount();
        var loaded = registry.getCounter(new MetricID("classloader.loadedClasses.total")).getCount();
        var loadedAfter = classLoading.getTotalLoadedClassCount();
        var unloadedBefore = classLoading.getUnloadedClassCount();
        var unloaded = registry.getCounter(new MetricID("classloader.unloadedClasses.total")).getCount();
        var unloadedAfter = classLoading.getUnloadedClassCount();

        assertTrue(loadedBefore <= loaded && loaded <= loadedAfter, loadedBefore + " <= " + loaded + " <= " + loadedAfter);
        assertTrue(unloadedBefore <= unloaded && unloaded <= unloadedAfter,
                unloadedBefore + " <= " + unloaded + " <= " + unloadedAfter);
    }

    /** "Base Metrics", gc.time: "This attribute displays -1 if the collection elapsed time is undefined". */
    @Test
    void anUndefinedTimeStaysMinusOneInSeconds() {
        assertEquals(-1.0, BaseMetricsRegistrar.secondsFromMillis(-1));
        assertEquals(1.5, BaseMetricsRegistrar.secondsFromMillis(1_500));
    }

    @Test
    void isIdempotentWhenCalledTwice() {
        var registry = new MetricRegistryImpl(MetricRegistry.BASE_SCOPE);
        var registrar = new BaseMetricsRegistrar();

        registrar.register(registry);
        var first = registry.getMetricIDs();
        registrar.register(registry);

        assertTrue(first.size() >= 13);
        assertEquals(first, registry.getMetricIDs());
    }

    private static MetricRegistryImpl registered() {
        var registry = new MetricRegistryImpl(MetricRegistry.BASE_SCOPE);
        new BaseMetricsRegistrar().register(registry);
        return registry;
    }

    private static void assertGauge(MetricRegistryImpl registry, String name, String unit) {
        assertNotNull(registry.getGauge(new MetricID(name)), name + " is not a gauge");
        assertEquals(unit, registry.getMetadata(name).getUnit(), name);
    }

    private static double gaugeValue(MetricRegistryImpl registry, MetricID id) {
        var gauge = registry.getGauge(id);
        assertNotNull(gauge, id + " is not a gauge");
        return gauge.getValue().doubleValue();
    }

    private static long idsNamed(MetricRegistryImpl registry, String name) {
        return registry.getMetricIDs().stream().filter(id -> id.getName().equals(name)).count();
    }

    private static void assertBetween(double low, double value, double high, String what) {
        assertTrue(low <= value && value <= high, what + ": " + low + " <= " + value + " <= " + high);
    }
}

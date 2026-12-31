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

import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;

import java.lang.management.ManagementFactory;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Registers the base metrics of MicroProfile Metrics 5.1.1 (section "Base Metrics") in the BASE registry, with the
 * name, type, unit, tags and description the specification gives each of them, read from the JVM MXBeans.
 *
 * <p>A value an MXBean gives in milliseconds ({@code gc.time}, {@code jvm.uptime}) is converted to seconds, as the
 * specification requires; a negative value, which the MXBean gives when the JVM cannot measure it, stays {@code -1}.
 * {@code gc.total}, {@code classloader.loadedClasses.total} and {@code classloader.unloadedClasses.total} are counters
 * whose count is the MXBean's.</p>
 *
 * <p>Not registered, as the specification allows: the thread pool metrics ({@code threadpool.*}), vendor specific;
 * and {@code cpu.processCpuLoad} and {@code cpu.processCpuTime}, which only
 * {@code com.sun.management.OperatingSystemMXBean} gives. Reading it would take a {@code requires jdk.management}
 * that the module descriptor and the architecture rules of {@code dirac-core} do not allow (java.management only).</p>
 */
public final class BaseMetricsRegistrar {
    private static final double MILLIS_PER_SECOND = 1_000.0;
    private static final double UNDEFINED = -1.0;

    private final AtomicBoolean registered = new AtomicBoolean();

    public void register(MetricRegistryImpl baseRegistry) {
        var registry = Objects.requireNonNull(baseRegistry, "baseRegistry must not be null");
        if (!registered.compareAndSet(false, true)) {
            return;
        }
        registerMemory(registry);
        registerGarbageCollectors(registry);
        registerRuntime(registry);
        registerThreads(registry);
        registerClassLoading(registry);
        registerOperatingSystem(registry);
    }

    /** Milliseconds to seconds; a negative value, "undefined" for the MXBean, stays {@code -1}. */
    static double secondsFromMillis(long millis) {
        return millis < 0 ? UNDEFINED : millis / MILLIS_PER_SECOND;
    }

    private static void registerMemory(MetricRegistryImpl registry) {
        var memory = ManagementFactory.getMemoryMXBean();
        gauge(registry, "memory.usedHeap", MetricUnits.BYTES,
                "Displays the amount of used heap memory in bytes.",
                () -> memory.getHeapMemoryUsage().getUsed());
        gauge(registry, "memory.committedHeap", MetricUnits.BYTES,
                "Displays the amount of memory in bytes that is committed for the Java virtual machine to use. "
                        + "This amount of memory is guaranteed for the Java virtual machine to use.",
                () -> memory.getHeapMemoryUsage().getCommitted());
        gauge(registry, "memory.maxHeap", MetricUnits.BYTES,
                "Displays the maximum amount of heap memory in bytes that can be used for memory management. "
                        + "This attribute displays -1 if the maximum heap memory size is undefined. "
                        + "This amount of memory is not guaranteed to be available for memory management if it is "
                        + "greater than the amount of committed memory. The Java virtual machine may fail to allocate "
                        + "memory even if the amount of used memory does not exceed this maximum size.",
                () -> memory.getHeapMemoryUsage().getMax());
    }

    private static void registerGarbageCollectors(MetricRegistryImpl registry) {
        var total = metadata("gc.total", MetricUnits.NONE,
                "Displays the total number of collections that have occurred. "
                        + "This attribute lists -1 if the collection count is undefined for this collector.");
        var time = metadata("gc.time", MetricUnits.SECONDS,
                "Displays the approximate accumulated collection elapsed time in seconds. "
                        + "This attribute displays -1 if the collection elapsed time is undefined for this collector. "
                        + "The Java virtual machine implementation may use a high resolution timer to measure the "
                        + "elapsed time. This attribute may display the same value even if the collection count has "
                        + "been incremented if the collection elapsed time is very short.");
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            var name = new Tag("name", collector.getName());
            registry.register(total, new CounterImpl(collector::getCollectionCount), name);
            registry.gauge(time, () -> secondsFromMillis(collector.getCollectionTime()), name);
        }
    }

    private static void registerRuntime(MetricRegistryImpl registry) {
        var runtime = ManagementFactory.getRuntimeMXBean();
        gauge(registry, "jvm.uptime", MetricUnits.SECONDS,
                "Displays the time elapsed since the start of the Java virtual machine in seconds.",
                () -> secondsFromMillis(runtime.getUptime()));
    }

    private static void registerThreads(MetricRegistryImpl registry) {
        var threads = ManagementFactory.getThreadMXBean();
        gauge(registry, "thread.count", MetricUnits.NONE,
                "Displays the current number of live threads including both daemon and non-daemon threads",
                threads::getThreadCount);
        gauge(registry, "thread.daemon.count", MetricUnits.NONE,
                "Displays the current number of live daemon threads.",
                threads::getDaemonThreadCount);
        gauge(registry, "thread.max.count", MetricUnits.NONE,
                "Displays the peak live thread count since the Java virtual machine started or peak was reset. "
                        + "This includes daemon and non-daemon threads.",
                threads::getPeakThreadCount);
    }

    private static void registerClassLoading(MetricRegistryImpl registry) {
        var classLoading = ManagementFactory.getClassLoadingMXBean();
        gauge(registry, "classloader.loadedClasses.count", MetricUnits.NONE,
                "Displays the number of classes that are currently loaded in the Java virtual machine.",
                classLoading::getLoadedClassCount);
        counter(registry, "classloader.loadedClasses.total",
                "Displays the total number of classes that have been loaded since the Java virtual machine has "
                        + "started execution.",
                classLoading::getTotalLoadedClassCount);
        counter(registry, "classloader.unloadedClasses.total",
                "Displays the total number of classes unloaded since the Java virtual machine has started execution.",
                classLoading::getUnloadedClassCount);
    }

    private static void registerOperatingSystem(MetricRegistryImpl registry) {
        var os = ManagementFactory.getOperatingSystemMXBean();
        gauge(registry, "cpu.availableProcessors", MetricUnits.NONE,
                "Displays the number of processors available to the Java virtual machine. "
                        + "This value may change during a particular invocation of the virtual machine.",
                os::getAvailableProcessors);
        gauge(registry, "cpu.systemLoadAverage", MetricUnits.NONE,
                "Displays the system load average for the last minute. The system load average is the sum of the "
                        + "number of runnable entities queued to the available processors and the number of runnable "
                        + "entities running on the available processors averaged over a period of time. The way in "
                        + "which the load average is calculated is operating system specific but is typically a "
                        + "damped time-dependent average. If the load average is not available, a negative value is "
                        + "displayed. This attribute is designed to provide a hint about the system load and may be "
                        + "queried frequently. The load average may be unavailable on some platforms where it is "
                        + "expensive to implement this method.",
                os::getSystemLoadAverage);
    }

    private static <T extends Number> void gauge(MetricRegistryImpl registry, String name, String unit,
                                                 String description, Supplier<T> value) {
        registry.gauge(metadata(name, unit, description), value);
    }

    private static void counter(MetricRegistryImpl registry, String name, String description, LongSupplier count) {
        registry.register(metadata(name, MetricUnits.NONE, description), new CounterImpl(count));
    }

    private static Metadata metadata(String name, String unit, String description) {
        return Metadata.builder().withName(name).withUnit(unit).withDescription(description).build();
    }
}

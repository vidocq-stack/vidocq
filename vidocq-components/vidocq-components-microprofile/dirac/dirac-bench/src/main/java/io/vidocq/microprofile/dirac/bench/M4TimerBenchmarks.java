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
package io.vidocq.microprofile.dirac.bench;

import io.vidocq.microprofile.dirac.cdi.internal.CountedInterceptor;
import io.vidocq.microprofile.dirac.cdi.internal.MetricRegistryProducerBean;
import io.vidocq.microprofile.dirac.cdi.internal.TimedInterceptor;
import io.vidocq.microprofile.dirac.internal.MetricRegistryImpl;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.annotation.Counted;
import org.eclipse.microprofile.metrics.annotation.Timed;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks M4: overhead d'appel CDI baseline vs @Counted vs @Timed,
 * plus enregistrement Counter/Timer sous 1000 virtual threads.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class M4TimerBenchmarks {

    @Benchmark
    public void plainCdiCall(InterceptorState state, Blackhole blackhole) {
        blackhole.consume(state.plainService.ping());
    }

    @Benchmark
    public void countedCdiCall(InterceptorState state, Blackhole blackhole) {
        blackhole.consume(state.countedService.ping());
    }

    @Benchmark
    public void timedCdiCall(InterceptorState state, Blackhole blackhole) {
        blackhole.consume(state.timedService.ping());
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void counterIncrementUnder1000VirtualThreads(VirtualThreadState state) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 1_000)
                    .mapToObj(ignored -> executor.submit(() -> state.counter.inc()))
                    .toList();
            for (var future : futures) {
                future.get();
            }
        }
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void timerUpdateUnder1000VirtualThreads(VirtualThreadState state) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 1_000)
                    .mapToObj(ignored -> executor.submit(() -> state.timer.update(Duration.ofNanos(1))))
                    .toList();
            for (var future : futures) {
                future.get();
            }
        }
    }

    @State(Scope.Benchmark)
    public static class InterceptorState {
        SeContainer container;
        PlainService plainService;
        CountedService countedService;
        TimedService timedService;

        @Setup(Level.Trial)
        public void setup() {
            container = SeContainerInitializer.newInstance()
                    .disableDiscovery()
                    .addBeanClasses(
                            MetricRegistryProducerBean.class,
                            CountedInterceptor.class,
                            TimedInterceptor.class,
                            PlainService.class,
                            CountedService.class,
                            TimedService.class
                    )
                    .initialize();
            plainService = container.select(PlainService.class).get();
            countedService = container.select(CountedService.class).get();
            timedService = container.select(TimedService.class).get();
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            if (container != null) {
                container.close();
            }
        }
    }

    @State(Scope.Benchmark)
    public static class VirtualThreadState {
        MetricRegistry registry;
        org.eclipse.microprofile.metrics.Counter counter;
        org.eclipse.microprofile.metrics.Timer timer;

        @Setup(Level.Trial)
        public void setup() {
            registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
            counter = registry.counter("bench.counter.vthreads");
            timer = registry.timer("bench.timer.vthreads");
        }
    }

    @ApplicationScoped
    public static class PlainService {
        public int ping() {
            return 1;
        }
    }

    @ApplicationScoped
    public static class CountedService {
        @Counted(name = "bench.counted.calls", absolute = true)
        public int ping() {
            return 1;
        }
    }

    @ApplicationScoped
    public static class TimedService {
        @Timed(name = "bench.timed.calls", absolute = true)
        public int ping() {
            return 1;
        }
    }
}


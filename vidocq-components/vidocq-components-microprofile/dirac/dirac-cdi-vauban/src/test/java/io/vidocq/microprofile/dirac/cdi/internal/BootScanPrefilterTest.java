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
package io.vidocq.microprofile.dirac.cdi.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Proxy;
import java.util.List;
import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.annotation.Counted;
import org.eclipse.microprofile.metrics.annotation.Gauge;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * At start-up, only the classes whose declaration names a metric annotation are loaded and scanned by reflection:
 * every bean class of the application used to be, although almost none declares a metric.
 */
class BootScanPrefilterTest {

    /** A stereotype-like annotation carrying {@code @Counted}, which the scan honours one level deep. */
    @Counted(name = "flagged", absolute = true)
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface CountedFlag {
    }

    @ApplicationScoped
    static class PlainService {
        String hello() {
            return "hello";
        }
    }

    @ApplicationScoped
    static class GaugedService {
        @Gauge(name = "prefilter.gauge", absolute = true, unit = "none")
        public Integer current() {
            return 7;
        }
    }

    @ApplicationScoped
    static class FlaggedService {
        @CountedFlag
        public void run() {
            // counted through the meta-annotation
        }
    }

    /** Counted at class level, and @Counted is @Inherited. */
    @Counted(name = "base", absolute = true)
    static class CountedBase {
    }

    @ApplicationScoped
    static class InheritingService extends CountedBase {
        public void work() {
            // counted through the inherited class annotation
        }
    }

    @ApplicationScoped
    static class ConstructorCountedService {
        @Counted(name = "constructed", absolute = true)
        ConstructorCountedService() {
            // counted at construction: the class names a metric through its constructor only
        }
    }

    /** An interface whose method names a metric: the bean class implementing it carries none (DRC-019). */
    public interface CountedContract {
        @Counted(name = "contract", absolute = true)
        void call();
    }

    @ApplicationScoped
    static class ContractService implements CountedContract {
        @Override
        public void call() {
            // the interface's annotation is not the bean's
        }
    }

    /** An interface whose default method names a metric, which a bean inherits (DRC-012). */
    public interface DefaultCountedContract {
        @Counted(name = "default.contract", absolute = true)
        default void call() {
            // counted through the bean
        }
    }

    @ApplicationScoped
    static class DefaultContractService implements DefaultCountedContract {
    }

    /** A superclass whose method names a metric, inherited by the bean, not overridden. */
    static class MethodCountedBase {
        @Counted(name = "inherited.method", absolute = true)
        public void ping() {
            // counted through the subclass
        }
    }

    @ApplicationScoped
    static class MethodInheritingService extends MethodCountedBase {
    }

    /** Records, for each class the container describes, what the prefilter decides. */
    public static class Probe implements jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension {
        static final java.util.Map<String, Boolean> DECISIONS = new java.util.concurrent.ConcurrentHashMap<>();

        @jakarta.enterprise.inject.build.compatible.spi.Enhancement(types = Object.class, withSubtypes = true)
        public void decide(jakarta.enterprise.lang.model.declarations.ClassInfo classInfo) {
            DECISIONS.put(classInfo.name(), DiracExtension.namesAMetric(classInfo));
        }
    }

    @BeforeEach
    void reset() {
        Probe.DECISIONS.clear();
    }

    @Test
    void onlyTheClassesNamingAMetricAreScanned() {
        try (SeContainer container = SeContainerInitializer.newInstance()
                .disableDiscovery()
                .addBeanClasses(DiracExtension.class, Probe.class, MetricRegistryProducerBean.class,
                        GaugeRegistrationBean.class, PlainService.class, GaugedService.class, FlaggedService.class,
                        InheritingService.class, ConstructorCountedService.class, ContractService.class,
                        MethodInheritingService.class, DefaultCountedContract.class, DefaultContractService.class)
                .initialize()) {

            assertEquals(false, Probe.DECISIONS.get(PlainService.class.getName()));
            assertEquals(false, Probe.DECISIONS.get(MetricRegistryProducerBean.class.getName()));
            assertEquals(true, Probe.DECISIONS.get(GaugedService.class.getName()));
            assertEquals(true, Probe.DECISIONS.get(FlaggedService.class.getName()));
            assertEquals(true, Probe.DECISIONS.get(InheritingService.class.getName()),
                    "an undescribed superclass may carry an inherited metric");
            assertEquals(true, Probe.DECISIONS.get(ConstructorCountedService.class.getName()));
            assertEquals(false, Probe.DECISIONS.get(ContractService.class.getName()),
                    "a metric an interface method names is not the bean's: nothing to scan (DRC-019)");
            assertEquals(true, Probe.DECISIONS.get(MethodInheritingService.class.getName()),
                    "a metric on an inherited method");
            assertEquals(true, Probe.DECISIONS.get(DefaultContractService.class.getName()),
                    "a metric on an inherited default method (DRC-012)");
            assertEquals(false, Probe.DECISIONS.get(DefaultCountedContract.class.getName()),
                    "an interface is not a bean (DRC-012)");
            var registry = container.select(MetricRegistryProducerBean.class).get().applicationRegistry();
            assertNotNull(registry.getGauge(new MetricID("prefilter.gauge")));
            assertNotNull(registry.getCounter(new MetricID("flagged")));
            assertNotNull(registry.getCounter(new MetricID("base")));
            assertNotNull(registry.getCounter(new MetricID("constructed")));
            assertNotNull(registry.getCounter(new MetricID("inherited.method")));
        }
    }

    /**
     * Quarkus (ArC): {@code ClassInfo.methods()} throws a {@code NullPointerException} when a supertype of the class
     * is not in its index, as {@code cassini-api} is not for the Cassini adapters {@code dirac-rest} ships
     * (BUG-20261205-33). The class is not read from its declaration: the reflective scan decides.
     */
    @Test
    void aClassTheContainerCannotReadIsLeftToTheReflectiveScan() {
        var unreadable = (ClassInfo) Proxy.newProxyInstance(ClassInfo.class.getClassLoader(),
                new Class<?>[] {ClassInfo.class}, (_, method, _) -> switch (method.getName()) {
                    case "isInterface" -> false;
                    case "annotations", "constructors" -> List.of();
                    case "methods" -> throw new NullPointerException();
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        assertTrue(DiracExtension.namesAMetric(unreadable));
    }
}

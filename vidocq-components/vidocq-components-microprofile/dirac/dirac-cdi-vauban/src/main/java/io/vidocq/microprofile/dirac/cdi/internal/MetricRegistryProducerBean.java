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

import io.vidocq.microprofile.dirac.internal.BaseMetricsRegistrar;
import io.vidocq.microprofile.dirac.internal.MetricRegistryImpl;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.spi.InjectionPoint;
import org.eclipse.microprofile.metrics.Counter;
import org.eclipse.microprofile.metrics.Gauge;
import org.eclipse.microprofile.metrics.Histogram;
import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.eclipse.microprofile.metrics.Timer;
import org.eclipse.microprofile.metrics.annotation.Metric;
import org.eclipse.microprofile.metrics.annotation.RegistryScope;
import org.eclipse.microprofile.metrics.annotation.RegistryType;

import java.lang.reflect.Member;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CDI producers for MicroProfile Metrics registries and injectable metric instances.
 *
 * <p>A single {@code @RegistryScope} producer (via {@link InjectionPoint}) is enough because
 * {@code @RegistryScope.scope} is {@code @Nonbinding} — CDI ignores the scope value
 * for bean resolution. The producer reads the real value at runtime.</p>
 */
@ApplicationScoped
public class MetricRegistryProducerBean {
    private final ConcurrentHashMap<String, MetricRegistry> registryMap = new ConcurrentHashMap<>();

    public MetricRegistryProducerBean() {
        registryMap.put(MetricRegistry.APPLICATION_SCOPE, new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE));
        var base = new MetricRegistryImpl(MetricRegistry.BASE_SCOPE);
        registryMap.put(MetricRegistry.BASE_SCOPE, base);
        registryMap.put(MetricRegistry.VENDOR_SCOPE, new MetricRegistryImpl(MetricRegistry.VENDOR_SCOPE));
        new BaseMetricsRegistrar().register(base);
    }

    // ------------------------------------------------------------------
    // Producers for MetricRegistry (by scope)
    // ------------------------------------------------------------------

    /**
     * Single producer for {@code @RegistryScope} — resolves the scope via the InjectionPoint
     * because {@code @RegistryScope.scope} is {@code @Nonbinding}.
     * Creates a new registry for any unknown scope (e.g. "customScope").
     *
     * <p>Also carries {@code @Default}: {@code @RegistryScope} is a CDI qualifier, so an
     * explicit {@code @Default} is required for the spec-mandated plain injection
     * ({@code @Inject MetricRegistry} — MP Metrics 5.1 §"MetricRegistry"), which then
     * resolves to the application scope (no annotation on the injection point).</p>
     */
    @Produces
    @Default
    @RegistryScope
    public MetricRegistry produceByScope(InjectionPoint ip) {
        String scope = MetricRegistry.APPLICATION_SCOPE;
        if (ip != null && ip.getAnnotated() != null) {
            RegistryScope ann = ip.getAnnotated().getAnnotation(RegistryScope.class);
            if (ann != null && !ann.scope().isBlank()) {
                scope = ann.scope();
            }
        }
        return registryMap.computeIfAbsent(scope, MetricRegistryImpl::new);
    }

    // Deprecated @RegistryType support (MP Metrics < 5.0 compat). Each legacy
    // type aliases the same-named scope registry (Metrics TCK
    // testMetricRegistryScopeDeprecatedRegistryType asserts getScope()); the
    // registries are created on demand — a plain .get() returned null when the
    // legacy qualifier was the first to touch a scope.
    @SuppressWarnings("deprecation")
    @Produces
    @RegistryType
    public MetricRegistry produceApplicationByType() {
        return registryMap.computeIfAbsent(MetricRegistry.APPLICATION_SCOPE, MetricRegistryImpl::new);
    }

    @SuppressWarnings("deprecation")
    @Produces
    @RegistryType(type = MetricRegistry.Type.BASE)
    public MetricRegistry produceBaseByType() {
        return registryMap.computeIfAbsent(MetricRegistry.BASE_SCOPE, MetricRegistryImpl::new);
    }

    @SuppressWarnings("deprecation")
    @Produces
    @RegistryType(type = MetricRegistry.Type.VENDOR)
    public MetricRegistry produceVendorByType() {
        return registryMap.computeIfAbsent(MetricRegistry.VENDOR_SCOPE, MetricRegistryImpl::new);
    }

    // ------------------------------------------------------------------
    // Producers for direct metric injection via @Inject
    // ------------------------------------------------------------------

    @Produces
    @Dependent
    public Counter produceCounter(InjectionPoint ip) {
        Metric ann = ip.getAnnotated().getAnnotation(Metric.class);
        String name = resolveMetricName(ip.getMember(), ann);
        Tag[] tags = resolveTags(ann);
        return registry(resolveScope(ann)).counter(name, tags);
    }

    @Produces
    @Dependent
    public Timer produceTimer(InjectionPoint ip) {
        Metric ann = ip.getAnnotated().getAnnotation(Metric.class);
        String name = resolveMetricName(ip.getMember(), ann);
        Tag[] tags = resolveTags(ann);
        return registry(resolveScope(ann)).timer(name, tags);
    }

    @Produces
    @Dependent
    public Histogram produceHistogram(InjectionPoint ip) {
        Metric ann = ip.getAnnotated().getAnnotation(Metric.class);
        String name = resolveMetricName(ip.getMember(), ann);
        Tag[] tags = resolveTags(ann);
        return registry(resolveScope(ann)).histogram(name, tags);
    }

    /**
     * Gauges cannot be created on demand — they are registered by their owning
     * bean (via {@code @Gauge} methods, at application start). The injected
     * handle therefore forwards to the registry lazily, so injection order
     * relative to gauge registration does not matter (TCK
     * {@code GaugeInjectionBeanTest}).
     */
    @SuppressWarnings("unchecked")
    @Produces
    @Dependent
    public <T extends Number> Gauge<T> produceGauge(InjectionPoint ip) {
        Metric ann = ip.getAnnotated().getAnnotation(Metric.class);
        String name = resolveMetricName(ip.getMember(), ann);
        MetricID metricId = new MetricID(name, resolveTags(ann));
        MetricRegistry registry = registry(resolveScope(ann));
        return () -> {
            Gauge<T> gauge = (Gauge<T>) registry.getGauge(metricId);
            if (gauge == null) {
                throw new IllegalStateException("No gauge registered for " + metricId);
            }
            return gauge.getValue();
        };
    }

    // ------------------------------------------------------------------
    // Internal access to the registry by scope
    // ------------------------------------------------------------------

    public MetricRegistry registry(String scope) {
        return registryMap.computeIfAbsent(scope, MetricRegistryImpl::new);
    }

    MetricRegistry applicationRegistry() {
        return registryMap.get(MetricRegistry.APPLICATION_SCOPE);
    }

    MetricRegistry baseRegistry() {
        return registryMap.get(MetricRegistry.BASE_SCOPE);
    }

    MetricRegistry vendorRegistry() {
        return registryMap.get(MetricRegistry.VENDOR_SCOPE);
    }

    // ------------------------------------------------------------------
    // Helpers for resolving names / tags / scope
    // ------------------------------------------------------------------

    private static String resolveMetricName(Member member, Metric ann) {
        if (ann != null && !ann.name().isBlank()) {
            return ann.absolute() ? ann.name() : MetricRegistry.name(member.getDeclaringClass(), ann.name());
        }
        if (ann != null && ann.absolute()) return member.getName();
        return MetricRegistry.name(member.getDeclaringClass(), member.getName());
    }

    private static String resolveScope(Metric ann) {
        if (ann == null) return MetricRegistry.APPLICATION_SCOPE;
        String s = ann.scope();
        return (s == null || s.isBlank()) ? MetricRegistry.APPLICATION_SCOPE : s;
    }

    private static Tag[] resolveTags(Metric ann) {
        if (ann == null || ann.tags().length == 0) return new Tag[0];
        return Arrays.stream(ann.tags())
                .filter(t -> t != null && !t.isBlank())
                .map(t -> {
                    int sep = t.indexOf('=');
                    if (sep <= 0 || sep == t.length() - 1) return null;
                    return new Tag(t.substring(0, sep).trim(), t.substring(sep + 1).trim());
                })
                .filter(t -> t != null)
                .toArray(Tag[]::new);
    }
}

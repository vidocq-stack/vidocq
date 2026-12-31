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

import io.vidocq.microprofile.dirac.spi.gen.MetricsCompanion;

import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resolution of compile-time {@code $$DiracMetrics} companions — generated
 * artifacts first, the reflective startup scan strictly as fallback (codegen
 * audit CG-05, same chain/counters pattern as cassini's AdapterRegistry and
 * cyrano's ClientProxyRegistry):
 *
 * <ol>
 *   <li><strong>ServiceLoader</strong> of {@link MetricsCompanion} — module-layer
 *       aware, so a strict Java module only declares
 *       {@code provides MetricsCompanion with com.acme.MyBean$$DiracMetrics};</li>
 *   <li><strong>Naming convention</strong> —
 *       {@code Class.forName(bean.getName() + "$$DiracMetrics")};</li>
 *   <li><strong>Fallback</strong> — {@code null}: the caller runs the
 *       {@code DiracExtension} annotation scan.</li>
 * </ol>
 */
final class CompanionRegistry {

    private static final System.Logger LOG = System.getLogger(CompanionRegistry.class.getName());
    private static final String SUFFIX = "$$DiracMetrics";

    private static final AtomicInteger SERVICE_LOADER_HITS = new AtomicInteger();
    private static final AtomicInteger PRE_GENERATED_HITS = new AtomicInteger();
    private static final AtomicInteger SCAN_FALLBACKS = new AtomicInteger();

    private CompanionRegistry() {
        // utility
    }

    /** Returns the companion for {@code beanClass}, or {@code null} (scan fallback). */
    static MetricsCompanion resolve(Class<?> beanClass) {
        MetricsCompanion companion = fromModuleLayer(beanClass);
        if (companion == null) {
            companion = fromServiceLoaders(beanClass);
        }
        if (companion != null) {
            SERVICE_LOADER_HITS.incrementAndGet();
            return companion;
        }
        return byNamingConvention(beanClass);
    }

    private static MetricsCompanion fromModuleLayer(Class<?> beanClass) {
        ModuleLayer layer = beanClass.getModule().getLayer();
        if (layer == null) {
            return null;
        }
        try {
            return indexOf(layer, () -> ServiceLoader.load(layer, MetricsCompanion.class)).get(beanClass);
        } catch (java.util.ServiceConfigurationError e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "MetricsCompanion layer scan failed: " + e);
            return null;
        }
    }

    private static MetricsCompanion fromServiceLoaders(Class<?> beanClass) {
        for (ClassLoader loader : candidateLoaders(beanClass)) {
            try {
                MetricsCompanion companion = indexOf(loader,
                        () -> ServiceLoader.load(MetricsCompanion.class, loader)).get(beanClass);
                if (companion != null) {
                    return companion;
                }
            } catch (java.util.ServiceConfigurationError e) {
                LOG.log(System.Logger.Level.DEBUG,
                        () -> "MetricsCompanion ServiceLoader scan failed on " + loader + ": " + e);
            }
        }
        return null;
    }

    /**
     * The companions a layer or a class loader provides, by bean class. The discovery resolves every class of the
     * deployment, and each lookup used to load and instantiate every provided companion again: the index is built once
     * per source. Only the few sources of the last deployment are kept, so a reloaded application releases the previous
     * ones (a {@code WeakHashMap} would not: its values reach their own class loader).
     */
    // Identity on purpose: a source is a module layer or a class loader, and the index belongs to that very one.
    @SuppressWarnings("ReferenceEquality")
    static Map<Class<?>, MetricsCompanion> indexOf(Object source,
                                                           java.util.function.Supplier<Iterable<MetricsCompanion>> provided) {
        synchronized (INDEXES) {
            for (var entry : INDEXES) {
                if (entry.source() == source) {
                    return entry.byBeanClass();
                }
            }
            var byBeanClass = new HashMap<Class<?>, MetricsCompanion>();
            for (MetricsCompanion companion : provided.get()) {
                byBeanClass.putIfAbsent(companion.beanClass(), companion);
            }
            if (INDEXES.size() == MAX_INDEXES) {
                INDEXES.removeFirst();
            }
            INDEXES.addLast(new Index(source, byBeanClass));
            return byBeanClass;
        }
    }

    private record Index(Object source, Map<Class<?>, MetricsCompanion> byBeanClass) {}

    /** A module layer and up to three class loaders take part in one deployment. */
    private static final int MAX_INDEXES = 4;
    private static final java.util.ArrayDeque<Index> INDEXES = new java.util.ArrayDeque<>();

    private static MetricsCompanion byNamingConvention(Class<?> beanClass) {
        String generatedName = beanClass.getName() + SUFFIX;
        try {
            Class<?> generated = Class.forName(generatedName, true, beanClass.getClassLoader());
            MetricsCompanion companion = (MetricsCompanion) generated.getDeclaredConstructor().newInstance();
            if (companion.beanClass() != beanClass) {
                LOG.log(System.Logger.Level.WARNING,
                        () -> generatedName + " targets " + companion.beanClass()
                                + " instead of " + beanClass + " — stale jar? Falling back to the scan.");
                return null;
            }
            PRE_GENERATED_HITS.incrementAndGet();
            return companion;
        } catch (ClassNotFoundException _) {
            return null;
        } catch (ReflectiveOperationException | ClassCastException e) {
            LOG.log(System.Logger.Level.WARNING,
                    () -> "Broken metrics companion " + generatedName
                            + " — falling back to the annotation scan: " + e);
            return null;
        }
    }

    private static Iterable<ClassLoader> candidateLoaders(Class<?> beanClass) {
        var loaders = new LinkedHashSet<ClassLoader>();
        if (beanClass.getClassLoader() != null) loaders.add(beanClass.getClassLoader());
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) loaders.add(tccl);
        ClassLoader self = CompanionRegistry.class.getClassLoader();
        if (self != null) loaders.add(self);
        return loaders;
    }

    // --- observability ------------------------------------------------------

    static void noteScanFallback() {
        SCAN_FALLBACKS.incrementAndGet();
    }

    static int serviceLoaderHits() {
        return SERVICE_LOADER_HITS.get();
    }

    static int preGeneratedHits() {
        return PRE_GENERATED_HITS.get();
    }

    static int scanFallbacks() {
        return SCAN_FALLBACKS.get();
    }

    static void resetForTests() {
        SERVICE_LOADER_HITS.set(0);
        PRE_GENERATED_HITS.set(0);
        SCAN_FALLBACKS.set(0);
        synchronized (INDEXES) {
            INDEXES.clear();
        }
    }
}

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
package io.vidocq.microprofile.ravel.internal;

import io.vidocq.microprofile.ravel.spi.LayeredConfigProviderResolver;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigBuilder;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * MP Config 3.1 §3.5 implementation of ConfigProviderResolver; one registry entry
 * per {@link ClassLoader}.
 *
 * <p>Discovered through {@link java.util.ServiceLoader} using both
 * {@code META-INF/services/...ConfigProviderResolver} and the Java Modules
 * {@code provides ... with} declaration.</p>
 *
 * <p><b>Thread-safety</b>: uses {@link ConcurrentHashMap} and atomic
 * {@code computeIfAbsent}; no {@code synchronized} and no {@code ThreadLocal}.</p>
 */
public final class RavelConfigProviderResolver extends ConfigProviderResolver implements LayeredConfigProviderResolver {

    private final ConcurrentMap<ClassLoader, Config> registry = new ConcurrentHashMap<>();

    public RavelConfigProviderResolver() {
        // ServiceLoader-friendly
    }

    @Override
    public Config getConfig() {
        return getConfig(currentClassLoader());
    }

    @Override
    public Config getConfig(ClassLoader loader) {
        ClassLoader cl = loader != null ? loader : currentClassLoader();
        return registry.computeIfAbsent(cl, this::buildDefaultConfig);
    }

    @Override
    public ConfigBuilder getBuilder() {
        return new RavelConfigBuilder();
    }

    @Override
    public void registerConfig(Config config, ClassLoader classLoader) {
        Objects.requireNonNull(config, "config");
        ClassLoader cl = classLoader != null ? classLoader : currentClassLoader();
        registry.put(cl, config);
    }

    /**
     * Unregisters {@code config} from every class loader and closes its sources and converters that are
     * {@link AutoCloseable}. A configuration that was never registered is closed all the same.
     */
    @Override
    // Identity on purpose: the very Config instance is released, not an equal one.
    @SuppressWarnings("ReferenceEquality")
    public void releaseConfig(Config config) {
        Objects.requireNonNull(config, "config");
        // Remove by value identity, independent of ClassLoader key.
        registry.values().removeIf(registered -> registered == config);
        close(config);
    }

    @Override
    public void releaseConfigs(ClassLoader root) {
        if (root == null) {
            return;
        }
        var released = new ArrayList<Config>();
        registry.forEach((loader, config) -> {
            if (isSameOrDescendant(loader, root) && registry.remove(loader, config)) {
                released.add(config);
            }
        });
        // A configuration also registered under a loader outside the layer is still in use.
        released.stream().filter(config -> !isRegistered(config)).forEach(RavelConfigProviderResolver::close);
    }

    // Identity on purpose, as in releaseConfig.
    @SuppressWarnings("ReferenceEquality")
    private boolean isRegistered(Config config) {
        return registry.values().stream().anyMatch(registered -> registered == config);
    }

    /** Closes what a released configuration of Ravel holds; another implementation manages its own. */
    private static void close(Config config) {
        if (config instanceof RavelConfig ravel) {
            ravel.close();
        }
    }

    /** Whether {@code root} is {@code loader} or one of its ancestors. */
    // Identity on purpose: class loaders are compared as instances.
    @SuppressWarnings("ReferenceEquality")
    private static boolean isSameOrDescendant(ClassLoader loader, ClassLoader root) {
        for (ClassLoader cl = loader; cl != null; cl = cl.getParent()) {
            if (cl == root) {
                return true;
            }
        }
        return false;
    }

    // -------- internals --------

    private Config buildDefaultConfig(ClassLoader cl) {
        return new RavelConfigBuilder()
                .forClassLoader(cl)
                .addDefaultSources()
                .addDiscoveredSources()
                .addDiscoveredConverters()
                .build();
    }

    private static ClassLoader currentClassLoader() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        return cl != null ? cl : RavelConfigProviderResolver.class.getClassLoader();
    }
}

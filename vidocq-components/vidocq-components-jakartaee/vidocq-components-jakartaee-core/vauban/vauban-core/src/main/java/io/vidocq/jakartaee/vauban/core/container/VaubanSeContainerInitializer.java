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
package io.vidocq.jakartaee.vauban.core.container;

import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import jakarta.enterprise.inject.spi.Extension;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class VaubanSeContainerInitializer extends SeContainerInitializer {

    /**
     * The property that lets a test put an instance behind the client proxies of a bean
     * ({@link io.vidocq.jakartaee.vauban.api.InstanceOverrides}): {@code true}, or a string that says {@code true} or
     * {@code false} in any case. Any other value stops the start.
     */
    public static final String INSTANCE_OVERRIDES = "io.vidocq.vauban.instanceOverrides";

    private final List<Class<?>> beanClasses = new ArrayList<>();
    private final List<SyntheticPackage> packages = new ArrayList<>();
    private final List<Class<?>> selectedAlternatives = new ArrayList<>();
    private final List<Class<? extends Annotation>> selectedAlternativeStereotypes = new ArrayList<>();
    private ClassLoader classLoader;
    private boolean discoveryDisabled = false;
    private final Map<String, Object> properties = new HashMap<>();

    /** A package of the synthetic bean archive, with its sub-packages or alone. */
    private record SyntheticPackage(String name, boolean recursively) {
    }

    @Override
    public SeContainerInitializer addBeanClasses(Class<?>... classes) {
        beanClasses.addAll(List.of(classes));
        return this;
    }

    @Override
    public SeContainerInitializer addPackages(Class<?>... packageClasses) {
        return addPackages(false, packageClasses);
    }

    @Override
    public SeContainerInitializer addPackages(boolean scanRecursively, Class<?>... packageClasses) {
        for (var c : packageClasses) {
            packages.add(new SyntheticPackage(c.getPackageName(), scanRecursively));
        }
        return this;
    }

    @Override
    public SeContainerInitializer addPackages(Package... pkgs) {
        return addPackages(false, pkgs);
    }

    @Override
    public SeContainerInitializer addPackages(boolean scanRecursively, Package... pkgs) {
        for (var p : pkgs) {
            packages.add(new SyntheticPackage(p.getName(), scanRecursively));
        }
        return this;
    }

    @Override
    public SeContainerInitializer addExtensions(Extension... extensions) {
        // Portable extensions not supported — BCE only
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public SeContainerInitializer addExtensions(Class<? extends Extension>... extensions) {
        return this;
    }

    @Override
    public SeContainerInitializer enableInterceptors(Class<?>... interceptorClasses) {
        beanClasses.addAll(List.of(interceptorClasses));
        return this;
    }

    @Override
    public SeContainerInitializer enableDecorators(Class<?>... decoratorClasses) {
        return this;
    }

    @Override
    public SeContainerInitializer selectAlternatives(Class<?>... alternativeClasses) {
        selectedAlternatives.addAll(List.of(alternativeClasses));
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public SeContainerInitializer selectAlternativeStereotypes(Class<? extends Annotation>... alternativeStereotypeClasses) {
        selectedAlternativeStereotypes.addAll(List.of(alternativeStereotypeClasses));
        return this;
    }

    @Override
    public SeContainerInitializer addProperty(String key, Object value) {
        properties.put(key, value);
        return this;
    }

    @Override
    public SeContainerInitializer setProperties(Map<String, Object> properties) {
        this.properties.clear();
        this.properties.putAll(properties);
        return this;
    }

    @Override
    public SeContainerInitializer disableDiscovery() {
        this.discoveryDisabled = true;
        return this;
    }

    @Override
    public SeContainerInitializer setClassLoader(ClassLoader classLoader) {
        this.classLoader = classLoader;
        return this;
    }

    @Override
    public SeContainer initialize() {
        var builder = VaubanContainer.builder();

        var cl = classLoader != null ? classLoader : Thread.currentThread().getContextClassLoader();
        builder.classLoader(cl);

        if (discoveryDisabled) {
            builder.beanArchive(false);
        } else {
            // Default SE discovery: scan all bean archives (JARs/dirs with META-INF/beans.xml)
            builder.scanBeanArchivesFromClasspath();
        }

        // CDI 4.1 §25.1: what the application adds forms a synthetic bean archive, next to the ones the discovery
        // finds. It behaves like an explicit one (bean-discovery-mode=all), so that a class is a bean even without a
        // bean-defining annotation. Force them (BCE classes are excluded inside the builder).
        for (var pkg : packages) {
            builder.scanSyntheticArchivePackage(pkg.name(), pkg.recursively());
        }
        for (var cls : beanClasses) {
            builder.addSyntheticArchiveClass(cls);
        }
        builder.instanceOverrides(instanceOverrides(properties.get(INSTANCE_OVERRIDES)));
        selectedAlternatives.forEach(builder::selectAlternative);
        selectedAlternativeStereotypes.forEach(builder::selectAlternativeStereotype);

        return new VaubanSeContainer(builder.build());
    }

    /** The value of {@link #INSTANCE_OVERRIDES}: absent is off, anything but a boolean is an error, not off. */
    private static boolean instanceOverrides(Object value) {
        return switch (value) {
            case null -> false;
            case Boolean on -> on;
            case String text when "true".equalsIgnoreCase(text.strip()) -> true;
            case String text when "false".equalsIgnoreCase(text.strip()) -> false;
            default -> throw new IllegalArgumentException(INSTANCE_OVERRIDES + " must be true or false, not " + value);
        };
    }
}

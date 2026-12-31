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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.WriterInterceptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Configures the {@link Feature}s of a stack while it is built (Jakarta REST 4.0 {@code Feature}): each class once, in
 * the order they come, against a {@link FeatureContext} of the server, which sees the properties of the
 * {@code Application}. A feature another one registers is configured at once, and the providers they register are
 * kept, in order, for the builder. A feature that throws, and a provider it registers that cannot be made, stop the
 * build: Cassini ran no feature at all, so that an authentication filter a feature registered did not run
 * (vidocq-security-scans#101).
 */
final class StackFeatures {

    private static final System.Logger LOG = System.getLogger(StackFeatures.class.getName());

    /** The interfaces that make a class a provider of the server (Jakarta REST 4.0 §4, §6). */
    private static final List<Class<?>> CONTRACTS = List.of(MessageBodyReader.class, MessageBodyWriter.class,
            ExceptionMapper.class, ContextResolver.class, ParamConverterProvider.class, ContainerRequestFilter.class,
            ContainerResponseFilter.class, ReaderInterceptor.class, WriterInterceptor.class, DynamicFeature.class,
            Feature.class);

    private final Function<Class<?>, Object> maker;
    private final Predicate<Class<?>> resource;
    private final Map<String, Object> properties;
    private final Set<Class<?>> configured = new HashSet<>();
    private final Set<Feature> enabled = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final List<Object> components = new ArrayList<>();

    /**
     * @param maker      makes a provider class registered by its class; throws when it cannot
     * @param resource   whether a class is a resource, which the builder reads (its annotations)
     * @param properties the properties of the {@code Application}
     */
    StackFeatures(Function<Class<?>, Object> maker, Predicate<Class<?>> resource, Map<String, Object> properties) {
        this.maker = maker;
        this.resource = resource;
        this.properties = properties == null ? new LinkedHashMap<>() : new LinkedHashMap<>(properties);
    }

    /** Whether {@code type} implements an interface of a provider of the server. */
    static boolean isProviderType(Class<?> type) {
        for (Class<?> contract : CONTRACTS) {
            if (contract.isAssignableFrom(type)) return true;
        }
        return false;
    }

    /** Configures {@code feature}, unless a feature of its class was configured already. */
    void configure(Feature feature) {
        if (!configured.add(feature.getClass())) return;
        boolean on;
        try {
            on = feature.configure(new Context());
        } catch (RuntimeException e) {
            throw new IllegalStateException("The feature " + feature.getClass().getName()
                    + " failed while the REST application was built: " + e.getMessage(), e);
        }
        if (on) enabled.add(feature);
    }

    /** The providers the features registered, in order; the features among them were configured. */
    List<Object> components() {
        return components;
    }

    /** What a feature registers through, the contracts and priorities given being those of the class. */
    private final class Context implements FeatureContext {
        /** A resource or a class of no provider interface is left out, with a WARNING: a feature registers providers. */
        private boolean accepted(Class<?> type) {
            if (!resource.test(type) && isProviderType(type)) return true;
            LOG.log(System.Logger.Level.WARNING, "A feature registered {0}, which is no provider of the server: ignored",
                    type.getName());
            return false;
        }

        private void addInstance(Object component) {
            if (component == null || !accepted(component.getClass())) return;
            components.add(component);
            if (component instanceof Feature feature) configure(feature);
        }

        private void addClass(Class<?> componentClass) {
            if (componentClass == null || configured.contains(componentClass) || !accepted(componentClass)) return;
            addInstance(maker.apply(componentClass));
        }

        @Override public Configuration getConfiguration() { return new ServerConfiguration(); }
        @Override public FeatureContext property(String name, Object value) {
            if (value == null) properties.remove(name);
            else properties.put(name, value);
            return this;
        }
        @Override public FeatureContext register(Class<?> componentClass) { addClass(componentClass); return this; }
        @Override public FeatureContext register(Class<?> componentClass, int priority) { return register(componentClass); }
        @Override public FeatureContext register(Class<?> componentClass, Class<?>... contracts) { return register(componentClass); }
        @Override public FeatureContext register(Class<?> componentClass, Map<Class<?>, Integer> contracts) { return register(componentClass); }
        @Override public FeatureContext register(Object component) { addInstance(component); return this; }
        @Override public FeatureContext register(Object component, int priority) { return register(component); }
        @Override public FeatureContext register(Object component, Class<?>... contracts) { return register(component); }
        @Override public FeatureContext register(Object component, Map<Class<?>, Integer> contracts) { return register(component); }
    }

    /** The configuration a feature sees: the server's, with what the features registered and set so far. */
    private final class ServerConfiguration implements Configuration {
        @Override public RuntimeType getRuntimeType() { return RuntimeType.SERVER; }
        @Override public Map<String, Object> getProperties() { return Collections.unmodifiableMap(properties); }
        @Override public Object getProperty(String name) { return properties.get(name); }
        @Override public Collection<String> getPropertyNames() { return Collections.unmodifiableSet(properties.keySet()); }
        @Override public boolean isEnabled(Feature feature) { return enabled.contains(feature); }
        @Override public boolean isEnabled(Class<? extends Feature> featureClass) {
            return enabled.stream().anyMatch(featureClass::isInstance);
        }
        @SuppressWarnings("ReferenceEquality") // an instance is registered when it is that very object: identity
        @Override public boolean isRegistered(Object component) {
            return components.stream().anyMatch(registered -> registered == component);
        }
        @Override public boolean isRegistered(Class<?> componentClass) { return getClasses().contains(componentClass); }
        @Override public Map<Class<?>, Integer> getContracts(Class<?> componentClass) { return Map.of(); }
        @Override public Set<Class<?>> getClasses() {
            Set<Class<?>> classes = new LinkedHashSet<>();
            components.forEach(component -> classes.add(component.getClass()));
            return classes;
        }
        @Override public Set<Object> getInstances() {
            Set<Object> instances = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            instances.addAll(components);
            return instances;
        }
    }
}

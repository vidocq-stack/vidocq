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

import io.vidocq.jakartaee.cassini.internal.filter.FilterRegistry;
import io.vidocq.jakartaee.cassini.internal.gen.AdapterRegistry;
import io.vidocq.jakartaee.cassini.internal.gen.RuntimeGeneration;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.jakartaee.cassini.spi.resource.ResourceFactory;
import jakarta.ws.rs.core.Application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Function;

/**
 * Implementation of {@link CassiniStack.Builder} — assembles the router, invoker and
 * registries from a JAX-RS {@link Application} and a {@link ResourceFactory}.
 *
 * <p>Extracts the bootstrap logic that was previously inlined in
 * {@code ChappeRuntimeDelegate.ChappeSeBootstrapInstance}.</p>
 */
final class CassiniStackBuilderImpl implements CassiniStack.Builder {

    private static final System.Logger LOG = System.getLogger(CassiniStackBuilderImpl.class.getName());

    private Application application;
    private ResourceFactory resourceFactory;
    private BeanProvider beanProvider;
    private boolean statistics = true;
    private final List<Object> extraProviders = new ArrayList<>();
    /** Guards given to the builder, in addition to those {@link ServiceLoader} finds. */
    private final List<io.vidocq.jakartaee.cassini.spi.security.LocatorGuard> locatorGuards = new ArrayList<>();

    @Override
    public CassiniStack.Builder application(Application app) {
        this.application = app;
        return this;
    }

    @Override
    public CassiniStack.Builder resourceFactory(ResourceFactory factory) {
        this.resourceFactory = factory;
        return this;
    }

    @Override
    public CassiniStack.Builder provider(Object providerInstance) {
        if (providerInstance != null) extraProviders.add(providerInstance);
        return this;
    }

    @Override
    public CassiniStack.Builder beanProvider(BeanProvider provider) {
        this.beanProvider = provider;
        return this;
    }

    @Override
    public CassiniStack.Builder statistics(boolean enabled) {
        this.statistics = enabled;
        return this;
    }

    @Override
    public CassiniStack build() {
        Set<Class<?>> resourceClasses = new LinkedHashSet<>();
        Map<Class<?>, Object> resourceSingletons = new LinkedHashMap<>();
        List<Object> sharedClassProviders = new ArrayList<>();
        collectApplication(resourceClasses, resourceSingletons, sharedClassProviders);
        Set<Class<?>> listed = Set.copyOf(resourceClasses);
        Set<Class<?>> providersOnly = mergeBeanClasses(resourceClasses);

        Set<Class<?>> pathClasses = new LinkedHashSet<>();
        Registries providers = new Registries(new FilterRegistry(), new MessageBodyRegistry(),
                new ExceptionMapperRegistry());
        for (Class<?> c : resourceClasses) {
            if (c.isAnnotationPresent(jakarta.ws.rs.Path.class) && !providersOnly.contains(c)) pathClasses.add(c);
        }
        registerProviders(providers, resourceClasses, listed, resourceSingletons, sharedClassProviders);

        var routes = onSingletonClasses(RouteRegistry.discover(pathClasses.toArray(Class<?>[]::new)),
                resourceSingletons);
        RuntimeGeneration.stackBuilt(pathClasses);
        // §6.5.5: run DynamicFeatures on each resource method — they register
        // their per-method filters/interceptors (e.g. RolesAllowedDynamicFeature →
        // @RolesAllowed/@DenyAll/@PermitAll). Without this call, features were collected
        // but never applied: authorisation was not wired up.
        providers.filters().applyDynamicFeatures(routes);
        var router = new UriRouter(routes);

        Set<Class<?>> sharedByFactory = java.util.concurrent.ConcurrentHashMap.newKeySet();
        var invoker = new Invoker(resolver(Map.copyOf(resourceSingletons), sharedByFactory), providers.bodies(),
                providers.mappers());
        invoker.setObservedSharedResources(sharedByFactory);
        invoker.setFilters(providers.filters());
        // §9: allows the Invoker to de-proxy a CDI bean (actual contextual instance)
        // for @Context injection into @RequestScoped resources (cf. BeanProvider).
        invoker.setBeanProvider(beanProvider);
        // §9.2.1 / §10.2: @Context Application and the @ApplicationPath of the matched
        // resource template come from the deployment's Application (CASSINI-028).
        if (application != null) invoker.setApplication(application);
        invoker.setSingletonResources(resourceSingletons.keySet());
        invoker.setLocatorGuards(locatorGuards());

        RequestStatistics counters = statistics ? new RequestStatistics() : null;
        var adapter = new DefaultCassiniHttpAdapter(router, invoker, counters);
        return new CassiniStackImpl(adapter, router.routes(), counters);
    }

    /**
     * §3.6, §6.5.2, §6.5.5: the routes of a resource class that the {@code Application} serves with an instance of a
     * subclass, as that subclass knows them. The annotations that secure a method or bind filters to it may be on the
     * subclass's override, and the request runs on the instance. The routes were read on the class that carries
     * {@code @Path} alone. The instance is also served under its own class, which the routes now name.
     */
    private static List<ResourceMethod> onSingletonClasses(List<ResourceMethod> routes, Map<Class<?>, Object> singletons) {
        if (singletons.isEmpty()) return routes;
        Map<Class<?>, Object> byOwnClass = new LinkedHashMap<>();
        List<ResourceMethod> out = new ArrayList<>(routes.size());
        for (ResourceMethod route : routes) {
            Object instance = route.locatorChain() == null || route.locatorChain().isEmpty()
                    ? singletons.get(route.beanClass()) : null;
            if (instance == null || instance.getClass() == route.beanClass()) {
                out.add(route);
                continue;
            }
            out.add(route.onInstanceOf(instance.getClass()));
            byOwnClass.put(instance.getClass(), instance);
        }
        byOwnClass.forEach(singletons::putIfAbsent);
        return out;
    }

    /**
     * Registers the providers: the {@code @Provider} classes, the providers the {@code Application} lists, the ones
     * given to the builder, the {@code Feature} and {@code DynamicFeature} service providers (§4.1.2), then the ones the
     * features they hold registered, a class registered already left out (Configurable#register).
     */
    private void registerProviders(Registries providers, Set<Class<?>> classes, Set<Class<?>> listed,
                                   Map<Class<?>, Object> singletons, List<Object> sharedClassProviders) {
        Function<Class<?>, Object> maker = c -> makeProvider(c, providers);
        StackFeatures features = new StackFeatures(maker,
                c -> c.isAnnotationPresent(jakarta.ws.rs.Path.class), applicationProperties());
        Set<Class<?>> providerClasses = new LinkedHashSet<>();
        for (Class<?> c : classes) {
            if (isProvider(c) || listedProvider(c, listed)) {
                Object inst = singletons.computeIfAbsent(c, maker);
                // Its annotations are c's: a bean provider may hand out a client proxy that does not extend c.
                providers.register(inst, c);
                providerClasses.add(c);
                if (inst instanceof jakarta.ws.rs.core.Feature feature) features.configure(feature);
            }
        }
        // Extra providers passed explicitly via builder.provider(), and the singletons of the Application that another
        // singleton shares its annotated class with: each one is a provider of its own.
        List<Object> extras = new ArrayList<>(extraProviders);
        extras.addAll(sharedClassProviders);
        for (Object inst : extras) {
            Class<?> c = jaxrsAnnotatedClass(inst.getClass());
            singletons.putIfAbsent(c, inst);
            providers.register(inst, inst.getClass());
            providerClasses.add(c);
            if (inst instanceof jakarta.ws.rs.core.Feature feature) features.configure(feature);
        }
        registerServiceProviders(features, providers, providerClasses);
        for (Object inst : features.components()) {
            Class<?> c = jaxrsAnnotatedClass(inst.getClass());
            if (providerClasses.add(c)) providers.register(inst, c);
        }
    }

    /**
     * §4.1.2: configures the {@code Feature} service providers and registers the {@code DynamicFeature} ones, a class
     * registered already left out, unless the {@code Application} turns them off.
     */
    private void registerServiceProviders(StackFeatures features, Registries providers, Set<Class<?>> providerClasses) {
        if (!FeatureServices.enabled(applicationProperties())) return;
        for (jakarta.ws.rs.core.Feature feature : FeatureServices.load(jakarta.ws.rs.core.Feature.class)) {
            features.configure(feature);
        }
        for (var dynamic : FeatureServices.load(jakarta.ws.rs.container.DynamicFeature.class)) {
            if (providerClasses.add(dynamic.getClass())) providers.register(dynamic, dynamic.getClass());
        }
    }

    /** The properties of the {@code Application}, or null without one. */
    private Map<String, Object> applicationProperties() {
        return application == null ? null : application.getProperties();
    }

    /** A guard that checks each sub-resource locator before it runs, in addition to those found as services. */
    CassiniStackBuilderImpl locatorGuard(io.vidocq.jakartaee.cassini.spi.security.LocatorGuard guard) {
        locatorGuards.add(guard);
        return this;
    }

    /** The guards {@link ServiceLoader} finds (a security brick's), then those given to the builder. */
    private List<io.vidocq.jakartaee.cassini.spi.security.LocatorGuard> locatorGuards() {
        List<io.vidocq.jakartaee.cassini.spi.security.LocatorGuard> all = new ArrayList<>();
        ServiceLoader.load(io.vidocq.jakartaee.cassini.spi.security.LocatorGuard.class).forEach(all::add);
        all.addAll(locatorGuards);
        return List.copyOf(all);
    }

    /** The registries a provider instance is added to. */
    private record Registries(FilterRegistry filters, MessageBodyRegistry bodies, ExceptionMapperRegistry mappers) {
        /** Registers {@code inst}, its annotations and type arguments read on {@code registeredClass} (CASSINI-066). */
        void register(Object inst, Class<?> registeredClass) {
            filters.register(inst, registeredClass);
            if (inst instanceof jakarta.ws.rs.ext.MessageBodyReader<?> r) bodies.addReader(r, registeredClass);
            if (inst instanceof jakarta.ws.rs.ext.MessageBodyWriter<?> w) bodies.addWriter(w, registeredClass);
            mappers.register(inst, registeredClass);
        }
    }

    /**
     * Adds the classes the {@link BeanProvider} discovers ({@code @Path} and {@code @Provider} beans). An
     * {@link Application} that lists classes or singletons publishes those and no other resource (Jakarta REST 4.0
     * §2.3.2): it gets the {@code @Provider} beans alone, which the platform's extensions register, their security
     * filters included. One that lists nothing gets every bean. Up to 0.5.0 every {@code @Path} bean was added to every
     * {@code Application}, so a resource an application restricted to one answered under the path of another
     * (vidocq-security-scans#126, scan finding {@code 20261203-F19}).
     *
     * @return the classes added for their {@code @Provider} role alone: a bean that is also a {@code @Path} resource
     *         the {@code Application} does not list is no route
     */
    private Set<Class<?>> mergeBeanClasses(Set<Class<?>> resourceClasses) {
        if (beanProvider == null) return Set.of();
        boolean listed = !resourceClasses.isEmpty();
        Set<Class<?>> providersOnly = new LinkedHashSet<>();
        for (Class<?> bean : beanProvider.getResourceClasses()) {
            Class<?> jaxrsClass = jaxrsAnnotatedClass(bean);
            if (!listed || resourceClasses.contains(jaxrsClass)) {
                resourceClasses.add(jaxrsClass);
            } else if (isProvider(jaxrsClass)) {
                resourceClasses.add(jaxrsClass);
                providersOnly.add(jaxrsClass);
            }
        }
        return providersOnly;
    }

    private static boolean isProvider(Class<?> c) {
        return c != null && c.isAnnotationPresent(jakarta.ws.rs.ext.Provider.class);
    }

    /**
     * Whether the {@code Application} lists {@code c} as a provider: a class or a singleton of {@code getClasses()} or
     * {@code getSingletons()} that implements a provider interface, with or without {@code @Provider}, which marks a
     * class for discovery only (Jakarta REST 4.0 §2.1, §4.1). Only the annotated ones counted, so that a filter listed
     * without it did not run (vidocq-security-scans#101). A resource is no provider.
     */
    private static boolean listedProvider(Class<?> c, Set<Class<?>> listed) {
        return c != null && listed.contains(c) && !c.isAnnotationPresent(jakarta.ws.rs.Path.class)
                && StackFeatures.isProviderType(c);
    }

    /**
     * The classes and singletons of the {@link Application}, singletons keyed by their JAX-RS class. Another singleton
     * that shares that class (two subclasses of an annotated provider, say) took the place of the one kept: a provider it
     * replaced is given back in {@code sharedClassProviders}, to be registered for itself, and a resource that would be
     * replaced is logged, the last one being the one served.
     */
    @SuppressWarnings("java:S1874") // Application.getSingletons() is deprecated, but an application may still override it
    private void collectApplication(Set<Class<?>> resourceClasses, Map<Class<?>, Object> resourceSingletons,
                                    List<Object> sharedClassProviders) {
        if (application == null) return;
        if (application.getClasses() != null) resourceClasses.addAll(application.getClasses());
        if (application.getSingletons() != null) {
            for (Object o : application.getSingletons()) {
                Class<?> jaxrsClass = jaxrsAnnotatedClass(o.getClass());
                resourceClasses.add(jaxrsClass);
                Object replaced = resourceSingletons.put(jaxrsClass, o);
                if (replaced == null || replaced == o) continue;
                if (StackFeatures.isProviderType(replaced.getClass())) {
                    sharedClassProviders.add(replaced);
                } else {
                    LOG.log(System.Logger.Level.WARNING, "The Application lists two singletons of " + jaxrsClass
                            + " (" + replaced.getClass().getName() + " and " + o.getClass().getName() + "): only the last"
                            + " one is served");
                }
            }
        }
    }

    /**
     * A provider instance: from the BeanProvider when it manages it, else its widest public constructor whose
     * parameters are {@code @Context} values the stack supplies (§4.1.3), else its constructor without arguments. One
     * that cannot be made stops the build: left out, a filter meant as a check (an authentication filter, say) left the
     * application open (vidocq-security-scans#101).
     */
    private Object makeProvider(Class<?> k, Registries registries) {
        if (beanProvider != null) {
            try {
                return beanProvider.getBean(k);
            } catch (IllegalArgumentException _) {
                // not managed by the BeanProvider: its constructors below
            }
        }
        var injected = InjectedConstructors.providerConstructor(k);
        if (injected.isPresent()) {
            return InjectedConstructors.newProvider(injected.get(), type -> providerContext(type, registries));
        }
        try {
            return k.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The provider " + k.getName() + " cannot be made: it is no bean, and has"
                    + " neither a public constructor without arguments nor one of @Context parameters only", e);
        }
    }

    /**
     * §4.1.3: the {@code @Context} value of type {@code type} for a provider constructor. The deployment's
     * {@code Application} and {@code Providers}; the values of a request resolve the request being processed when a
     * provider method uses them, since the provider is made before any request ({@link ProviderContexts}).
     */
    private Object providerContext(Class<?> type, Registries registries) {
        if (type == Application.class) return application != null ? application : new Application();
        if (type == jakarta.ws.rs.ext.Providers.class) {
            return new io.vidocq.jakartaee.cassini.internal.context.CassiniProviders(registries.bodies(), registries.mappers(),
                    registries.filters().contextResolvers());
        }
        return ProviderContexts.forProvider(type, null, null);
    }

    /** Resolves a resource instance: singleton, BeanProvider, ResourceFactory, generated adapter, reflection. */
    private Function<Class<?>, Object> resolver(Map<Class<?>, Object> singletons, Set<Class<?>> sharedByFactory) {
        final ResourceFactory factory = resourceFactory;
        // The last instance the factory made of each class, held weakly: one it makes again is one requests share.
        final Map<Class<?>, java.lang.ref.WeakReference<Object>> lastMade = new java.util.concurrent.ConcurrentHashMap<>();
        final BeanProvider bp = beanProvider;
        return cls -> {
            Object fixed = singletons.get(cls);
            if (fixed != null) return fixed;
            if (bp != null) {
                try {
                    var requestBean = bp.getRequestBean(cls);
                    RequestCompletion.release(Invoker.currentRequest(), requestBean.release());
                    return requestBean.instance();
                } catch (IllegalArgumentException _) {
                    // fallback: factory or newInstance
                }
            }
            if (factory != null) {
                Object made = factory.create(cls);
                var previous = lastMade.put(cls, new java.lang.ref.WeakReference<>(made));
                if (previous != null && previous.get() == made) sharedByFactory.add(cls);
                return made;
            }
            return newResource(cls);
        };
    }

    /**
     * §3.1.2: the widest public constructor the request can supply the parameters of; when it is the one without
     * arguments, M6a: the generated adapter's newInstance() rather than reflection.
     */
    private static Object newResource(Class<?> cls) {
        var injected = InjectedConstructors.resourceConstructor(cls);
        if (injected.isPresent()) return InjectedConstructors.newResource(injected.get());
        var adapter = AdapterRegistry.lookup(cls);
        if (adapter.isPresent()) {
            try {
                return adapter.get().newInstance();
            } catch (UnsupportedOperationException _) {
                // no no-arg ctor — fall through to the reflective path
            }
        }
        try {
            return cls.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate " + cls, e);
        }
    }

    /**
     * Walks the class hierarchy to find the class carrying {@code @Path}
     * or {@code @Provider}. Required for CDI proxies.
     */
    static Class<?> jaxrsAnnotatedClass(Class<?> c) {
        Class<?> cur = c;
        while (cur != null && cur != Object.class) {
            if (cur.isAnnotationPresent(jakarta.ws.rs.Path.class)
                    || cur.isAnnotationPresent(jakarta.ws.rs.ext.Provider.class)) {
                return cur;
            }
            cur = cur.getSuperclass();
        }
        return c;
    }
}

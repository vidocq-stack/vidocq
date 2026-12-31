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
package io.vidocq.runtime.extensions.jakartaee.cassini;

import io.vidocq.jakartaee.cassini.cdi.vauban.VaubanRequestScopeFilter;
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.runtime.extensions.jakartaee.cassini.CassiniMountHandlerProvider.PackageScopedBeanProvider;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A mount's {@code include-packages} and {@code exclude-packages}: what resource classes each mount serves. */
class PackageScopedBeanProviderTest {

    /** The name of the mount under test. */
    private static final String MOUNT = "api";

    /** The resource classes of the whole application, from four packages. */
    private static final Set<Class<?>> ALL = new LinkedHashSet<>(List.of(String.class, List.class, ArrayList.class,
            Callable.class));

    /** A bean index that knows the resource classes only. */
    private record Index(Set<Class<?>> resources) implements BeanProvider {

        @Override
        public <T> T getBean(Class<T> type) {
            return null;
        }

        @Override
        public Object contextualInstance(Class<?> type, Object bean) {
            return bean;
        }

        @Override
        public Set<Class<?>> getResourceClasses() {
            return resources;
        }
    }

    /**
     * The annotations of a class as a deployment's index reads them in its class file; read here by reflection, which
     * gives the same names for the classes of this test.
     */
    private static final Function<Class<?>, Optional<Set<String>>> ANNOTATIONS = c -> Optional.of(
            Arrays.stream(c.getDeclaredAnnotations()).map(a -> a.annotationType().getName())
                    .collect(Collectors.toUnmodifiableSet()));

    /** A mount of {@code classes} that serves {@code include} but {@code exclude}. */
    private static PackageScopedBeanProvider scoped(Set<Class<?>> classes, List<String> include,
                                                    List<String> exclude) {
        return new PackageScopedBeanProvider(MOUNT, new Index(classes), ANNOTATIONS, include, exclude);
    }

    @Test
    void aPackageIncludesItsSubPackagesUnlessTheyAreExcluded() {
        BeanProvider scoped = scoped(ALL, List.of("java.util"), List.of("java.util.concurrent"));

        assertEquals(Set.of(List.class, ArrayList.class), scoped.getResourceClasses());
    }

    @Test
    void withoutIncludesEveryPackageButTheExcludedOnesIsServed() {
        BeanProvider scoped = scoped(ALL, List.of(), List.of("java.util"));

        assertEquals(Set.of(String.class), scoped.getResourceClasses());
    }

    @Test
    void aPrefixMatchesWholePackageNamesOnly() {
        BeanProvider scoped = scoped(ALL, List.of("java.util.conc", "java.lang"), List.of());

        assertEquals(Set.of(String.class), scoped.getResourceClasses());
    }

    /**
     * The filter scopes the resources, never the providers: a provider left out of a mount takes its checks with it,
     * as Cervantes' authentication filter and {@code @RolesAllowed} feature did (BUG-20261204-15).
     */
    @Test
    void everyProviderStaysWhateverThePackagesOfTheMount() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(VaubanRequestScopeFilter.class);
        index.add(ApplicationFilter.class);

        BeanProvider included = scoped(index, List.of("java.util"), List.of());
        BeanProvider excluded = scoped(index, List.of(), List.of("io.vidocq", "java.util"));

        assertEquals(Set.of(List.class, ArrayList.class, Callable.class, VaubanRequestScopeFilter.class,
                ApplicationFilter.class), included.getResourceClasses());
        assertEquals(Set.of(String.class, VaubanRequestScopeFilter.class, ApplicationFilter.class),
                excluded.getResourceClasses());
    }

    /** A provider of the application, in a package no mount includes. */
    @Provider
    static final class ApplicationFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            // lets every request through
        }
    }

    /** A class that is both a resource and a provider. */
    @Path("/both")
    @Provider
    static final class ResourceAndFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            // lets every request through
        }
    }

    /**
     * A class that is both a resource and a provider, on a mount that does not serve its package, stops the start: as a
     * provider it applies to the mount, as a resource it must not answer there, and Cassini cannot keep half of it.
     */
    @Test
    void aResourceThatIsAlsoAProviderOutsideTheMountStopsTheStart() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(ResourceAndFilter.class);
        BeanProvider scoped = scoped(index, List.of("java.util"), List.of());

        var failure = assertThrows(IllegalStateException.class, scoped::getResourceClasses);

        assertTrue(failure.getMessage().contains("'" + MOUNT + "'"), failure.getMessage());
        assertTrue(failure.getMessage().contains(ResourceAndFilter.class.getName()), failure.getMessage());
    }

    @Test
    void aResourceThatIsAlsoAProviderStaysOnAMountThatServesItsPackage() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(ResourceAndFilter.class);
        BeanProvider scoped = scoped(index, List.of(ResourceAndFilter.class.getPackageName()), List.of());

        assertEquals(Set.of(ResourceAndFilter.class), scoped.getResourceClasses());
    }

    /**
     * A class the deployment's index does not know counts as a provider: it stays on every mount, since leaving a
     * provider out would drop its checks. The Vauban bean provider adds one, its request scope filter.
     */
    @Test
    void aClassTheIndexDoesNotKnowStaysOnEveryMount() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(VaubanRequestScopeFilter.class);
        Function<Class<?>, Optional<Set<String>>> unknownFilter = c -> c == VaubanRequestScopeFilter.class
                ? Optional.empty() : ANNOTATIONS.apply(c);
        var scoped = new PackageScopedBeanProvider(MOUNT, new Index(index), unknownFilter, List.of("java.lang"),
                List.of());

        assertEquals(Set.of(String.class, VaubanRequestScopeFilter.class), scoped.getResourceClasses());
        assertEquals(List.of(VaubanRequestScopeFilter.class), scoped.providersOutside());
    }

    /**
     * Any other class the index does not know stops the start of a scoped mount: taken for a provider, as it was, a
     * resource would be served on a mount that leaves its package out (BUG-20261210-122).
     */
    @Test
    void anotherClassTheIndexDoesNotKnowStopsTheStartOfAScopedMount() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(ResourceAndFilter.class);
        Function<Class<?>, Optional<Set<String>>> unknownResource = c -> c == ResourceAndFilter.class
                ? Optional.empty() : ANNOTATIONS.apply(c);
        var scoped = new PackageScopedBeanProvider(MOUNT, new Index(index), unknownResource, List.of("java.lang"),
                List.of());

        var failure = assertThrows(IllegalStateException.class, scoped::getResourceClasses);

        assertTrue(failure.getMessage().contains("'" + MOUNT + "'"), failure.getMessage());
        assertTrue(failure.getMessage().contains(ResourceAndFilter.class.getName()), failure.getMessage());
        assertThrows(IllegalStateException.class, scoped::providersOutside);
    }

    /**
     * The providers left out of the warning are those Vidocq ships, in the packages of its bricks and runtime
     * extensions; not every class of {@code io.vidocq}, which a third-party extension or an application may use.
     */
    @Test
    void theProvidersOfVidocqAreThoseOfItsBricksAndRuntimeExtensions() {
        List<String> vidocq = CassiniMountHandlerProvider.VIDOCQ_PROVIDER_PACKAGES;

        assertTrue(CassiniMountHandlerProvider.inPackages(vidocq, "io.vidocq.microprofile.cervantes.jaxrs"));
        assertTrue(CassiniMountHandlerProvider.inPackages(vidocq, "io.vidocq.runtime.extensions.microprofile.knock"));
        assertFalse(CassiniMountHandlerProvider.inPackages(vidocq, "io.vidocq.vcu.audit"));
        assertFalse(CassiniMountHandlerProvider.inPackages(vidocq, "io.vidocq.runtime.examples.rest"));
    }

    /** The providers of packages a mount does not serve, which apply to it all the same: what its start warns about. */
    @Test
    void theProvidersOfPackagesTheMountDoesNotServeAreListed() {
        Set<Class<?>> index = new LinkedHashSet<>(ALL);
        index.add(VaubanRequestScopeFilter.class);
        index.add(ApplicationFilter.class);
        var scoped = scoped(index, List.of("java.util"), List.of());
        var all = scoped(index, List.of(), List.of());

        assertEquals(List.of(VaubanRequestScopeFilter.class, ApplicationFilter.class), scoped.providersOutside());
        assertEquals(List.of(), all.providersOutside());
    }

    /** The warning names the providers of the application only: those of Vidocq apply to every mount by design. */
    @Test
    void theWarningNamesTheProvidersOfTheApplicationOnly() {
        assertEquals(Optional.empty(), CassiniMountHandlerProvider.outsideProvidersWarning(MOUNT,
                List.of(VaubanRequestScopeFilter.class)));

        String warning = CassiniMountHandlerProvider.outsideProvidersWarning(MOUNT,
                List.of(VaubanRequestScopeFilter.class, Callable.class, ArrayList.class)).orElseThrow();

        assertTrue(warning.contains("'" + MOUNT + "'"), warning);
        assertTrue(warning.contains("java.util.concurrent.Callable, java.util.ArrayList"), warning);
        assertFalse(warning.contains(VaubanRequestScopeFilter.class.getName()), warning);
    }

    @Test
    void beansAreLookedUpInTheWholeIndex() {
        Object bean = new Object();
        BeanProvider scoped = scoped(ALL, List.of("java.lang"), List.of());

        assertSame(bean, scoped.contextualInstance(Object.class, bean));
        assertNull(scoped.getBean(String.class));
    }

    /** What ends a resource after its request is the delegate's: the filter left it out (BUG-20261118-01). */
    @Test
    void aResourceForARequestIsTheDelegatesWithItsRelease() {
        Runnable release = () -> { /* ends the instance */ };
        var instance = new BeanProvider.RequestInstance<Object>("resource", release);
        BeanProvider scoped = new PackageScopedBeanProvider(MOUNT, new Releasing(ALL, instance), ANNOTATIONS,
                List.of("java.lang"), List.of());

        assertSame(instance, scoped.getRequestBean(Object.class));
    }

    /** A bean index that makes each resource for a request with {@code instance}. */
    private record Releasing(Set<Class<?>> resources, BeanProvider.RequestInstance<Object> instance)
            implements BeanProvider {

        @Override
        public <T> T getBean(Class<T> type) {
            return null;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> RequestInstance<T> getRequestBean(Class<T> type) {
            return (RequestInstance<T>) instance;
        }

        @Override
        public Set<Class<?>> getResourceClasses() {
            return resources;
        }
    }
}

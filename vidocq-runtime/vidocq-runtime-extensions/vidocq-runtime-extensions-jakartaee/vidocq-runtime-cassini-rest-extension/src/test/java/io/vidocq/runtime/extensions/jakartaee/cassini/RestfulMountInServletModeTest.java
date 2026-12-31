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
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code restful} mount when the REST resources are a Servlet of the Foy deployment (BUG-20261210-121): the mount is
 * served by Chappe, before Foy and outside its security, so it may serve the platform's operations endpoints only,
 * unless it opts in.
 */
class RestfulMountInServletModeTest {

    private static final String MOUNT = "api";

    /** The annotations of a class as the deployment's index reads them; by reflection here, which gives the same. */
    private static final Function<Class<?>, Optional<Set<String>>> ANNOTATIONS = c -> Optional.of(
            Arrays.stream(c.getDeclaredAnnotations()).map(a -> a.annotationType().getName())
                    .collect(Collectors.toUnmodifiableSet()));

    /** A resource of the application. */
    @Path("/orders")
    static final class Orders {
    }

    /** A provider of the application. */
    @Provider
    static final class Audit implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            // lets every request through
        }
    }

    @Test
    void theResourcesOfTheApplicationAreTheResourcesNotItsProviders() {
        Set<Class<?>> classes = new LinkedHashSet<>(List.of(Orders.class, Audit.class,
                VaubanRequestScopeFilter.class));

        assertEquals(List.of(Orders.class.getName()),
                CassiniMountHandlerProvider.applicationResources(classes, ANNOTATIONS));
    }

    /** The request scope filter of the Vauban bean provider is a provider, though the index never reads it. */
    @Test
    void theRequestScopeFilterTheIndexDoesNotKnowIsAProvider() {
        Function<Class<?>, Optional<Set<String>>> unknownFilter = c -> c == VaubanRequestScopeFilter.class
                ? Optional.empty() : ANNOTATIONS.apply(c);

        assertEquals(List.of(), CassiniMountHandlerProvider.applicationResources(
                Set.of(VaubanRequestScopeFilter.class, Audit.class), unknownFilter));
    }

    /** Any other class the index does not know may be a resource: it counts as one, and the start stops. */
    @Test
    void anotherClassTheIndexDoesNotKnowCountsAsAResource() {
        Function<Class<?>, Optional<Set<String>>> unknownAudit = c -> c == Audit.class
                ? Optional.empty() : ANNOTATIONS.apply(c);

        assertEquals(List.of(Audit.class.getName()),
                CassiniMountHandlerProvider.applicationResources(Set.of(Audit.class), unknownAudit));
    }

    @Test
    void theOperationsEndpointsAreThePackagesOfHealthMetricsAndOpenApi() {
        assertTrue(CassiniMountHandlerProvider.inPackages(CassiniMountHandlerProvider.OPERATIONS_PACKAGES,
                "io.vidocq.microprofile.knock.jaxrs"));
        assertTrue(CassiniMountHandlerProvider.inPackages(CassiniMountHandlerProvider.OPERATIONS_PACKAGES,
                "io.vidocq.microprofile.dirac.rest"));
        assertTrue(CassiniMountHandlerProvider.inPackages(CassiniMountHandlerProvider.OPERATIONS_PACKAGES,
                "io.vidocq.microprofile.grimm.cdi"));
        assertFalse(CassiniMountHandlerProvider.inPackages(CassiniMountHandlerProvider.OPERATIONS_PACKAGES,
                "io.vidocq.knockout"));
        assertFalse(CassiniMountHandlerProvider.inPackages(CassiniMountHandlerProvider.OPERATIONS_PACKAGES,
                "io.vidocq.runtime.it.health"));
    }

    @Test
    void aMountOfTheOperationsEndpointsOnlyStartsWithoutAWord() {
        assertEquals(Optional.empty(), CassiniMountHandlerProvider.servletModeWarning(MOUNT, false, List.of()));
    }

    @Test
    void aMountOfResourcesOfTheApplicationStopsTheStartWithTheWaysOut() {
        List<String> resources = List.of(Orders.class.getName());

        var refused = assertThrows(IllegalStateException.class,
                () -> CassiniMountHandlerProvider.servletModeWarning(MOUNT, false, resources));

        String message = refused.getMessage();
        assertTrue(message.contains("Mount 'api'"), message);
        assertTrue(message.contains(Orders.class.getName()), message);
        assertTrue(message.contains("vidocq.http.mount.api.include-packages=io.vidocq.microprofile.knock,io.vidocq.microprofile.dirac,"
                + "io.vidocq.microprofile.grimm"), message);
        assertTrue(message.contains("vidocq.rest.mode=chappe"), message);
        assertTrue(message.contains("vidocq.http.mount.api.outside-servlet-security=true"), message);
        // Removing the mount helps only where Foy serves the resources (BUG-20261210-123).
        assertTrue(message.contains("@ApplicationPath"), message);
        assertTrue(message.contains("BUG-20261210-123"), message);
    }

    /** The opt-in has no effect outside servlet mode: the start says so rather than ignore it without a word. */
    @Test
    void theOptInOutsideServletModeIsReportedAsIgnored() {
        String notice = CassiniMountHandlerProvider.ignoredOptInNotice(MOUNT, RestMode.CHAPPE, true).orElseThrow();

        assertTrue(notice.contains("vidocq.http.mount.api.outside-servlet-security=true has no effect"), notice);
        assertTrue(notice.contains("vidocq.rest.mode resolves to chappe"), notice);
        assertEquals(Optional.empty(), CassiniMountHandlerProvider.ignoredOptInNotice(MOUNT, RestMode.SERVLET, true));
        assertEquals(Optional.empty(), CassiniMountHandlerProvider.ignoredOptInNotice(MOUNT, RestMode.CHAPPE, false));
    }

    @Test
    void aMountThatOptedInStartsWithAWarningNamingItsResources() {
        String warning = CassiniMountHandlerProvider.servletModeWarning(MOUNT, true, List.of(Orders.class.getName()))
                .orElseThrow();

        assertTrue(warning.contains(Orders.class.getName()), warning);
        assertTrue(warning.contains("outside its security"), warning);
    }
}

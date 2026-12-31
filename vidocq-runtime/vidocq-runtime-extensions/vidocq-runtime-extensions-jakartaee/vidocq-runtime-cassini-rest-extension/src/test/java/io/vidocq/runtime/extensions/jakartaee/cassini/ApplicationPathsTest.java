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

import io.vidocq.jakartaee.cassini.spi.gen.ApplicationDescriptor;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class ApplicationPathsTest {

    static class Api extends Application {}

    static class Other extends Application {}

    record Descriptor(Class<?> applicationClass, String applicationPath) implements ApplicationDescriptor {}

    /** An application that lists a class, which Chappe serves alone. */
    static class Listing extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(String.class);
        }
    }

    /** A descriptor that makes its application, as cassini-processor generates it. */
    record Making(Class<?> applicationClass, String applicationPath, Supplier<Application> maker)
            implements ApplicationDescriptor {
        @Override
        public Application newApplication() {
            return maker.get();
        }
    }

    @Test
    void theGeneratedDescriptorGivesThePathWithoutAnyBean() {
        assertEquals("/api", ApplicationPaths.resolve(List.of(new Descriptor(Api.class, "api")), null));
    }

    @Test
    void thePathIsNormalized() {
        assertEquals("/api/v1", ApplicationPaths.resolve(List.of(new Descriptor(Api.class, "/api/v1/")), null));
    }

    @Test
    void aRootPathMountsOnTheRoot() {
        assertNull(ApplicationPaths.resolve(List.of(new Descriptor(Api.class, "/")), null));
        assertNull(ApplicationPaths.resolve(List.of(new Descriptor(Api.class, "")), null));
    }

    @Test
    void noDescriptorAndNoBeanManagerMeansNoPath() {
        assertNull(ApplicationPaths.resolve(List.of(), null));
    }

    @Test
    void severalApplicationsResolveByClassNameWhateverTheirOrder() {
        Descriptor api = new Descriptor(Api.class, "api");
        Descriptor other = new Descriptor(Other.class, "other");

        assertEquals("/api", ApplicationPaths.resolve(List.of(other, api), null));
        assertEquals("/api", ApplicationPaths.resolve(List.of(api, other), null));
    }

    /** vidocq-security-scans#101: the automatic Chappe mount reads what its Application lists. */
    @Test
    void theMountedApplicationIsTheOneItsDescriptorMakes() {
        Application made = ApplicationPaths.mountedApplication(
                List.of(new Making(Other.class, "other", Other::new), new Making(Api.class, "api", Api::new)), null);
        assertInstanceOf(Api.class, made, "the first by class name, whose path is mounted");
        assertNull(ApplicationPaths.mountedApplication(List.of(), null), "no Application");
    }

    @Test
    void anApplicationNothingCanMakeStopsTheStart() {
        List<ApplicationDescriptor> unmakeable = List.of(new Descriptor(Api.class, "api"));
        var failure = assertThrows(IllegalStateException.class,
                () -> ApplicationPaths.mountedApplication(unmakeable, null));
        assertTrue(failure.getMessage().contains(Api.class.getName()), failure.getMessage());
    }

    @Test
    void severalApplicationsOneOfWhichListsStopTheStart() {
        List<ApplicationDescriptor> descriptors = List.of(new Making(Api.class, "api", Api::new),
                new Making(Listing.class, "listing", Listing::new));
        var failure = assertThrows(IllegalStateException.class,
                () -> ApplicationPaths.mountedApplication(descriptors, null));
        assertTrue(failure.getMessage().contains(Listing.class.getName()), failure.getMessage());
    }

    @Test
    void severalApplicationsThatListNothingMountTheFirst() {
        Application made = ApplicationPaths.mountedApplication(List.of(new Making(Other.class, "other", Other::new),
                new Making(Api.class, "api", Api::new)), null);
        assertInstanceOf(Api.class, made);
    }

    @Test
    void theApplicationsOfTheDescriptorsComeByClassNameOnce() {
        Descriptor api = new Descriptor(Api.class, "api");
        Descriptor other = new Descriptor(Other.class, "other");

        assertEquals(List.of(Api.class, Other.class), ApplicationPaths.applications(List.of(other, api, other), null));
        assertEquals(List.of(), ApplicationPaths.applications(List.of(), null));
    }
}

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

import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The {@code Application} of a scoped mount lists what the application lists, less the classes and singletons the
 * mount does not serve.
 */
@SuppressWarnings({"deprecation", "java:S1874"}) // getSingletons, deprecated, is still how an Application lists
class PackageScopedApplicationTest {

    /** A resource the mount serves. */
    static final class Served {
    }

    /** A resource the mount does not serve. */
    static final class NotServed {
    }

    /** An {@code Application} listing {@code classes} and {@code singletons}, and the properties {@code props}. */
    private static Application listing(Set<Class<?>> classes, Set<Object> singletons, Map<String, Object> props) {
        return new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return classes;
            }

            @Override
            public Set<Object> getSingletons() {
                return singletons;
            }

            @Override
            public Map<String, Object> getProperties() {
                return props;
            }
        };
    }

    private static PackageScopedApplication scoped(Application delegate) {
        return new PackageScopedApplication(delegate, c -> c != NotServed.class);
    }

    @Test
    void theClassesTheMountDoesNotServeAreLeftOut() {
        var application = scoped(listing(new LinkedHashSet<>(List.of(NotServed.class, Served.class)), Set.of(),
                Map.of()));

        assertEquals(Set.of(Served.class), application.getClasses());
    }

    @Test
    void theSingletonsWhoseClassTheMountDoesNotServeAreLeftOut() {
        var served = new Served();
        var application = scoped(listing(Set.of(), new LinkedHashSet<>(List.of(new NotServed(), served)), Map.of()));

        assertEquals(Set.of(served), application.getSingletons());
    }

    @Test
    void anApplicationThatListsNothingStaysEmpty() {
        var application = scoped(listing(null, null, Map.of()));

        assertEquals(Set.of(), application.getClasses());
        assertEquals(Set.of(), application.getSingletons());
    }

    @Test
    void thePropertiesAreTheOnesOfTheApplication() {
        Map<String, Object> props = Map.of("key", "value");

        assertSame(props, scoped(listing(Set.of(), Set.of(), props)).getProperties());
    }
}

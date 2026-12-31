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

import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.Provider;
import org.junit.jupiter.api.Test;

import java.nio.file.FileSystems;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In servlet mode, cassini-servlet registers one Servlet per {@code Application} subclass that carries
 * {@code @ApplicationPath}, and creates that application by reflection: without one, nothing serves the resources
 * (BUG-20261211-71); with one whose module does not export its package to cassini-servlet, every request answers
 * 500 (BUG-20261211-72).
 */
class ServletModeApplicationsTest {

    @Path("/items")
    static class Items {}

    /** A resource whose path is on the interface it implements. */
    @Path("/orders")
    interface OrdersApi {}

    static class Orders implements OrdersApi {}

    @Provider
    static class SomeProvider {}

    static class Api extends Application {}

    @Test
    void resourcesWithoutAnApplicationArePutInAWarningWithTheWaysOut() {
        Optional<String> warning = ServletModeApplications.unserved(List.of(),
                List.of(Items.class, Orders.class, SomeProvider.class));

        assertTrue(warning.isPresent());
        String message = warning.get();
        assertTrue(message.contains("@ApplicationPath"), message);
        assertTrue(message.contains(Items.class.getName()), message);
        assertTrue(message.contains(Orders.class.getName()), message);
        assertFalse(message.contains(SomeProvider.class.getName()), "a provider is no resource: " + message);
        assertTrue(message.contains("vidocq.rest.mode=chappe"), message);
        assertTrue(message.contains("web.xml"), message);
    }

    @Test
    void anApplicationServesTheResources() {
        assertEquals(Optional.empty(), ServletModeApplications.unserved(List.of(Api.class), List.of(Items.class)));
    }

    @Test
    void providersAloneNeedNoApplication() {
        assertEquals(Optional.empty(), ServletModeApplications.unserved(List.of(), List.of(SomeProvider.class)));
    }

    @Test
    void anApplicationOfAPackageNotExportedToTheServletModuleIsNamed() {
        // sun.nio.fs: java.base exports it to a few JDK modules only.
        Class<?> hidden = FileSystems.getDefault().getClass();
        Module servlet = ServletModeApplications.class.getModule();

        assertEquals(List.of(hidden), ServletModeApplications.notExportedTo(List.of(hidden, String.class), servlet));
    }

    @Test
    void theRefusalNamesTheLineToAdd() {
        Class<?> hidden = FileSystems.getDefault().getClass();

        String message = ServletModeApplications.notExportedMessage(List.of(hidden));

        assertTrue(message.contains(hidden.getName()), message);
        assertTrue(message.contains("exports " + hidden.getPackageName() + " to io.vidocq.jakartaee.cassini.servlet;"), message);
        assertTrue(message.contains("vidocq.rest.mode=chappe"), message);
    }
}

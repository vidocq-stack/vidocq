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
package io.vidocq.jakartaee.cassini.it.weld;

import io.vidocq.jakartaee.cassini.cdi.CdiBeanProvider;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.AfterBeanDiscovery;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.inject.spi.Extension;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.jboss.weld.environment.se.Weld;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The interface of a REST client, the class of a synthetic bean, is no resource of this server (BUG-20261205-80). */
class WeldClientInterfaceTest {

    @Path("/remote")
    public interface RemoteApi {
        @GET
        String get();
    }

    public static class RemoteApiExtension implements Extension {
        void register(@Observes AfterBeanDiscovery discovery) {
            discovery.<RemoteApi>addBean().beanClass(RemoteApi.class).addType(RemoteApi.class).scope(Dependent.class)
                    .createWith(context -> () -> "remote");
        }
    }

    @Test
    void theInterfaceOfASyntheticBeanIsNotServed() {
        try (var container = new Weld().addExtension(new RemoteApiExtension()).initialize()) {
            var found = new CdiBeanProvider(CDI.current()).getResourceClasses();

            assertEquals("remote", container.select(RemoteApi.class).get().get(), "the client is a bean");
            assertTrue(found.contains(TaggedResource.class), found.toString());
            assertFalse(found.contains(RemoteApi.class), found.toString());
        }
    }
}

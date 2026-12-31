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
package io.vidocq.jakartaee.cassini.cdi.vauban;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A REST client registers a synthetic bean whose class is its interface, which carries {@code @Path}: it describes
 * another server, and this one must not serve it (BUG-20261205-80).
 */
class ClientInterfaceIsNoResourceTest {

    @Path("/remote")
    public interface RemoteApi {
        @GET
        String get();
    }

    @Path("/local")
    @ApplicationScoped
    public static class LocalResource {
        @GET
        public String get() {
            return "local";
        }
    }

    public static class RemoteApiCreator implements SyntheticBeanCreator<RemoteApi> {
        @Override
        public RemoteApi create(Instance<Object> lookup, Parameters params) {
            return () -> "remote";
        }
    }

    public static class RemoteApiExtension implements BuildCompatibleExtension {
        @Synthesis
        public void register(SyntheticComponents components) {
            components.addBean(RemoteApi.class).type(RemoteApi.class).scope(Dependent.class)
                    .createWith(RemoteApiCreator.class);
        }
    }

    @Test
    void theInterfaceOfASyntheticBeanIsNotServed() {
        try (var container = VaubanContainer.builder()
                .classLoader(getClass().getClassLoader())
                .addBeanClass(RemoteApiExtension.class)
                .addBeanClass(LocalResource.class)
                .build()) {
            Set<Class<?>> found = new VaubanBeanProvider(container).getResourceClasses();

            assertEquals("remote", container.select(RemoteApi.class).get(), "the client is a bean");
            assertEquals(Set.of(LocalResource.class, VaubanRequestScopeFilter.class), found);
        }
    }
}

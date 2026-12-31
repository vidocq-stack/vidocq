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

import jakarta.enterprise.inject.spi.BeanManager;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The start in servlet mode, Foy and cassini-servlet there, a resource and no {@code @ApplicationPath} application:
 * the WARNING of BUG-20261211-71, and the export check of BUG-20261211-72 in the same step, run whether a declarative
 * {@code restful} mount is configured or not. With a mount of the operations endpoints only, the start skipped both.
 */
class ServletModeStartTest {

    /** What {@link RestMode} looks up to tell that Foy and cassini-servlet are there. */
    private static final Set<String> SERVLET_MODE = Set.of(
            "io/vidocq/jakartaee/cassini/servlet/CassiniServletInitializer.class",
            "io/vidocq/runtime/extensions/jakartaee/foy/FoyExtension.class");

    @Path("/orders")
    @ApplicationScoped
    public static class Orders {

        @GET
        public String orders() {
            return "orders";
        }
    }

    private final List<String> warnings = new ArrayList<>();
    private final CassiniExtension cassini = new CassiniExtension(warnings::add);
    private ClassLoader previous;
    private VaubanContainer container;

    @BeforeEach
    void servletMode() {
        previous = Thread.currentThread().getContextClassLoader();
        URL somewhere = ServletModeStartTest.class.getResource("ServletModeStartTest.class");
        Thread.currentThread().setContextClassLoader(new ClassLoader("servlet-mode", previous) {
            @Override
            public URL getResource(String name) {
                return SERVLET_MODE.contains(name) ? somewhere : super.getResource(name);
            }
        });
        container = VaubanContainer.builder().lookup(MethodHandles.lookup()).addBeanClass(Orders.class).build();
    }

    @AfterEach
    void restore() {
        container.close();
        Thread.currentThread().setContextClassLoader(previous);
    }

    @Test
    void withoutAnApplicationTheStartWarns() {
        start(Map.of());

        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains(Orders.class.getName()), warnings.getFirst());
    }

    @Test
    void aDeclarativeMountOfTheOperationsEndpointsDoesNotSkipTheChecks() {
        start(Map.of("vidocq.http.mount.health.type", "restful",
                "vidocq.http.mount.health.include-packages", "io.vidocq.microprofile.knock"));

        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains("@ApplicationPath"), warnings.getFirst());
    }

    @Test
    void theChappeModeHasNoServletToCheck() {
        start(Map.of(RestMode.PROPERTY, "chappe", "vidocq.http.mount.api.type", "restful"));

        assertEquals(List.of(), warnings);
    }

    private void start(Map<String, String> settings) {
        ExtensionContext context = new SettingsContext(container, settings);
        cassini.configure(context.config());
        cassini.onStart(context);
    }

    /** The context of a boot with {@code settings} as its whole configuration. */
    private record SettingsContext(VaubanContainer container, Map<String, String> settings)
            implements ExtensionContext {

        @Override
        public BeanManager beanManager() {
            return container.getBeanManager();
        }

        @Override
        public <E> Optional<E> engine(Class<E> type) {
            return type.isInstance(container) ? Optional.of(type.cast(container)) : Optional.empty();
        }

        @Override
        public VidocqConfig config() {
            return new VidocqConfig() {
                @Override
                public Optional<String> getValue(String key) {
                    return Optional.ofNullable(settings.get(key));
                }

                @Override
                public <T> Optional<T> getValue(String key, Class<T> type) {
                    return getValue(key).map(type::cast);
                }

                @Override
                public <T> List<T> getValues(String key, Class<T> elementType) {
                    return List.of();
                }

                @Override
                public Iterable<String> getPropertyNames() {
                    return settings.keySet();
                }

                @Override
                public Iterable<ConfigSource> getConfigSources() {
                    return List.of();
                }
            };
        }
    }
}

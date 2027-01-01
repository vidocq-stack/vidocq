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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeEngineExtension;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeListener;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeMountPoint;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeServerBootstrap;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A mount scoped by {@code include-packages} serves what its packages hold, and what the {@code Application} lists
 * does not widen that: the resources it lists outside those packages are not served, its providers still run.
 */
class ScopedMountApplicationTest {

    private static final String TOKEN = "X-Token";
    private static final String SECRET = "secret";

    /** A check the application lists, without {@code @Provider}: a provider applies to every mount. */
    public static final class TokenCheck implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            if (!SECRET.equals(request.getHeaderString(TOKEN))) {
                request.abortWith(Response.status(Response.Status.UNAUTHORIZED).build());
            }
        }
    }

    @Path("/listed")
    @ApplicationScoped
    public static class Listed {
        @GET
        public String get() {
            return "listed";
        }
    }

    @ApplicationPath("/api")
    @ApplicationScoped
    public static class ListingApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Listed.class, TokenCheck.class);
        }
    }

    private final CassiniExtension cassini = new CassiniExtension();
    private final ChappeServerBootstrap servers = new ChappeServerBootstrap();
    private VaubanContainer container;
    private int port;
    private final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();

    /** Starts a declared mount whose {@code include-packages} is {@code include}, the application deployed. */
    private void start(String include) {
        start(include, true, Map.of());
    }

    /**
     * Starts a declared mount whose {@code include-packages} is {@code include}; {@code settings} are more values of
     * its configuration.
     */
    private void start(String include, boolean withApplication, Map<String, String> settings) {
        // The lookup of this module: no processor generated a component provider for the test classes
        // TokenCheck too: a deployment's index reads every class file of the application, the classes the
        // Application lists included
        var builder = VaubanContainer.builder().lookup(MethodHandles.lookup()).addBeanClass(Listed.class)
                .addBeanClass(TokenCheck.class);
        if (withApplication) builder.addBeanClass(ListingApplication.class);
        container = builder.build();
        ExtensionContext context = new RequestContextEventsTest.StartedContext(container);
        new ChappeEngineExtension().configure(context.config());
        cassini.configure(context.config());
        cassini.onStart(context);
        VidocqConfig base = context.config();
        VidocqConfig scoped = new VidocqConfig() {
            @Override
            public Optional<String> getValue(String key) {
                return base.getValue(key);
            }

            @Override
            public <T> Optional<T> getValue(String key, Class<T> type) {
                return settings.containsKey(key) ? Optional.of(type.cast(settings.get(key)))
                        : base.getValue(key, type);
            }

            @Override
            public <T> List<T> getValues(String key, Class<T> elementType) {
                return "vidocq.http.mount.declared.include-packages".equals(key)
                        ? List.of(elementType.cast(include)) : base.getValues(key, elementType);
            }

            @Override
            public Iterable<String> getPropertyNames() {
                return base.getPropertyNames();
            }

            @Override
            public Iterable<ConfigSource> getConfigSources() {
                return base.getConfigSources();
            }
        };
        ChappeMountPoint.instance().mount("/declared", new CassiniMountHandlerProvider().create(
                new MountConfig("declared", "/declared", ChappeListener.DEFAULT, 0, scoped, context)));
        servers.onStart(context);
        port = ChappeMountPoint.instance().boundPort(ChappeListener.DEFAULT).orElseThrow();
    }

    @AfterEach
    void stop() {
        servers.onStop();
        cassini.onStop();
        container.close();
        Thread.currentThread().setContextClassLoader(previousLoader);
    }

    /** Makes the class loader see Foy and cassini-servlet, so that the REST resources are a Servlet. */
    private void servletMode() {
        URL somewhere = ScopedMountApplicationTest.class.getResource("ScopedMountApplicationTest.class");
        Set<String> there = Set.of("io/vidocq/jakartaee/cassini/servlet/CassiniServletInitializer.class",
                "io/vidocq/runtime/extensions/jakartaee/foy/FoyExtension.class");
        Thread.currentThread().setContextClassLoader(new ClassLoader("servlet-mode", previousLoader) {
            @Override
            public URL getResource(String name) {
                return there.contains(name) ? somewhere : super.getResource(name);
            }
        });
    }

    @Test
    void aResourceTheApplicationListsOutsideThePackagesOfTheMountIsNotServed() throws IOException {
        start("com.acme.operations");

        assertEquals(404, status("/declared/listed", SECRET));
    }

    @Test
    void aResourceTheApplicationListsInThePackagesOfTheMountIsServedWithItsProviders() throws IOException {
        start(ScopedMountApplicationTest.class.getPackageName());

        assertEquals(401, status("/declared/listed", null), "without the token");
        assertEquals(200, status("/declared/listed", SECRET), "with the token");
    }

    @Test
    void aScopedMountWithoutAnApplicationServesWhatItsPackagesHold() throws IOException {
        start(ScopedMountApplicationTest.class.getPackageName(), false, Map.of());

        assertEquals(200, status("/declared/listed", null));
    }

    /** The check of the mount counts what the mount serves: the resource outside its packages is not among it. */
    @Test
    void inServletModeTheCheckOfAScopedMountLeavesOutTheResourcesOutsideItsPackages() {
        servletMode();

        // The resource the Application lists is outside the mount's packages, and the check it lists is a provider,
        // which goes around no Servlet security: the mount serves no resource of the application, the start goes on.
        assertDoesNotThrow(() -> start("com.acme.operations", true, Map.of(RestMode.PROPERTY, "servlet")));
    }

    @Test
    void inServletModeAResourceTheApplicationListsInThePackagesOfTheMountStopsTheStart() {
        servletMode();

        String here = ScopedMountApplicationTest.class.getPackageName();
        Map<String, String> servlet = Map.of(RestMode.PROPERTY, "servlet");
        var refused = assertThrows(IllegalStateException.class, () -> start(here, true, servlet));

        assertTrue(refused.getMessage().contains(Listed.class.getName()), refused.getMessage());
    }

    @Test
    void inServletModeAScopedMountWithoutAnApplicationChecksTheResourcesOfItsPackages() {
        servletMode();

        String here = ScopedMountApplicationTest.class.getPackageName();
        Map<String, String> servlet = Map.of(RestMode.PROPERTY, "servlet");
        var refused = assertThrows(IllegalStateException.class, () -> start(here, false, servlet));

        assertTrue(refused.getMessage().contains(Listed.class.getName()), refused.getMessage());
    }

    private int status(String path, String token) throws IOException {
        // HttpURLConnection: this module does not read java.net.http
        var connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        try {
            if (token != null) connection.setRequestProperty(TOKEN, token);
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }
}

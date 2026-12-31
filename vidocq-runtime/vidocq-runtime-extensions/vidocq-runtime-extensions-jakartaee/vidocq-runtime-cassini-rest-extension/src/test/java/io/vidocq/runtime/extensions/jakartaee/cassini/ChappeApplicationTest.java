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

import io.vidocq.runtime.extensions.essentials.chappe.ChappeEngineExtension;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeListener;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeMountPoint;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeServerBootstrap;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The automatic Chappe mount serves the {@code Application} whose {@code @ApplicationPath} it mounts, with what it
 * lists (Jakarta REST 4.0 §2.3.2, vidocq-security-scans#101): the stack was built from the beans alone, so that a
 * filter the {@code Application} lists did not run, and the resources it leaves out were served.
 */
class ChappeApplicationTest {

    private static final String TOKEN = "X-Token";
    private static final String SECRET = "secret";

    /** An authentication check the application lists, without {@code @Provider}. */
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

    @Path("/unlisted")
    @ApplicationScoped
    public static class Unlisted {
        @GET
        public String get() {
            return "unlisted";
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

    @BeforeEach
    void start() {
        // The lookup of this module: no processor generated a component provider for the test classes
        container = VaubanContainer.builder().lookup(MethodHandles.lookup()).addBeanClass(Listed.class)
                .addBeanClass(Unlisted.class).addBeanClass(ListingApplication.class).build();
        ExtensionContext context = new RequestContextEventsTest.StartedContext(container);
        new ChappeEngineExtension().configure(context.config());
        cassini.configure(context.config());
        cassini.onStart(context);
        // What ChappeMountConfigExtension does of vidocq.http.mount.declared.type=restful
        ChappeMountPoint.instance().mount("/declared", new CassiniMountHandlerProvider().create(
                new MountConfig("declared", "/declared", ChappeListener.DEFAULT, 0, context.config(), context)));
        servers.onStart(context);
        port = ChappeMountPoint.instance().boundPort(ChappeListener.DEFAULT).orElseThrow();
    }

    @AfterEach
    void stop() {
        servers.onStop();
        cassini.onStop();
        container.close();
    }

    @Test
    void theFilterTheApplicationListsRuns() throws IOException {
        assertEquals(401, status("/api/listed", null), "without the token");
        assertEquals(200, status("/api/listed", SECRET), "with the token");
    }

    @Test
    void aResourceTheApplicationDoesNotListIsNotServed() throws IOException {
        assertEquals(404, status("/api/unlisted", SECRET));
    }

    /**
     * vidocq-security-scans#349 (F302): a declarative {@code restful} mount reads the {@code Application} as the
     * automatic mount does. It built its stack from the beans alone: the filter the {@code Application} lists did not
     * run on it, and the beans it leaves out were served.
     */
    @Test
    void aDeclarativeMountRunsTheFilterTheApplicationLists() throws IOException {
        assertEquals(401, status("/declared/listed", null), "without the token");
        assertEquals(200, status("/declared/listed", SECRET), "with the token");
    }

    @Test
    void aDeclarativeMountDoesNotServeAResourceTheApplicationLeavesOut() throws IOException {
        assertEquals(404, status("/declared/unlisted", SECRET));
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

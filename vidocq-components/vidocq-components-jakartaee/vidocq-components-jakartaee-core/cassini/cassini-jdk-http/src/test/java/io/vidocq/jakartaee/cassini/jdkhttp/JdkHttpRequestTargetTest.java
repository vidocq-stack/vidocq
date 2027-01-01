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
package io.vidocq.jakartaee.cassini.jdkhttp;

import com.sun.net.httpserver.HttpServer;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request target that starts with two slashes is a network-path reference to {@code java.net.URI}: its first segment
 * is an authority, and the path the transport handed over lost it, so that {@code //admin/users} reached the resource of
 * {@code /users}. Nothing in front of the transport (a proxy, a filter on the path) sees it as that path. It is a
 * malformed target, refused with {@code 400} when a path is left to route, and left to the JDK server's own {@code 404}
 * when none is.
 */
class JdkHttpRequestTargetTest {

    @Path("users")
    public static class Users {
        @GET
        public String list() {
            return "users";
        }
    }

    @Path("admin")
    public static class Admin {
        @GET
        @Path("users")
        public String list() {
            return "admin users";
        }
    }

    private static String statusLineOf(HttpServer server, String target) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        }
    }

    @Test
    void aTargetWithTwoLeadingSlashesIsRefused() throws Exception {
        HttpServer server = JdkHttpAdapter.serve(0, new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Users.class, Admin.class);
            }
        });
        try {
            assertTrue(statusLineOf(server, "/users").contains(" 200 "), "a plain target is served");
            assertTrue(statusLineOf(server, "/admin/users").contains(" 200 "));
            assertEquals("HTTP/1.1 400 Bad Request", statusLineOf(server, "//admin/users"));
            // No path is left for the server to match a context on: it answers itself, and reaches no resource.
            assertTrue(!statusLineOf(server, "//users").contains(" 200 "), "a target with nothing but an authority");
        } finally {
            server.stop(0);
        }
    }
}

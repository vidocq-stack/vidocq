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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.SecurityConstraintDef;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.WebResourceCollectionDef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-115: without a page engine, a page of the application ({@code *.jsp}, {@code *.jspx}) answers 500 and
 * is never sent as its source by the default servlet; a constraint on its URL still applies.
 */
class PageSourceWithoutEngineTest {

    private static final String SOURCE = "<% String password = \"s3cr3t\"; %>";

    @TempDir
    Path root;

    private Server server;
    private Deployment deployment;
    private int port;

    /** Serves the files under {@link #root}. */
    private record Provider(Path root) implements VidocqServletContext.ResourceProvider {
        @Override
        public Set<String> listPaths(String path) {
            return Set.of();
        }

        @Override
        public InputStream openStream(String path) {
            Path p = root.resolve(path.substring(1));
            try {
                return Files.isRegularFile(p) ? Files.newInputStream(p) : null;
            } catch (IOException _) {
                return null;
            }
        }

        @Override
        public URL toUrl(String path) {
            Path p = root.resolve(path.substring(1));
            try {
                return Files.exists(p) ? p.toUri().toURL() : null;
            } catch (IOException _) {
                return null;
            }
        }
    }

    @BeforeEach
    void pages() throws IOException {
        Files.createDirectories(root.resolve("secured"));
        Files.writeString(root.resolve("admin.jsp"), SOURCE);
        Files.writeString(root.resolve("doc.jspx"), SOURCE);
        Files.writeString(root.resolve("secured/page.jsp"), SOURCE);
        Files.writeString(root.resolve("page.html"), "HTML");
    }

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
    }

    private void deploy() {
        var model = WebAppModel.builder("/")
                .securityConstraints(List.of(new SecurityConstraintDef(
                        List.of(new WebResourceCollectionDef("secured", List.of("/secured/*"), List.of(), List.of())),
                        List.of("admin"), null)))
                .build();
        deployment = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new Provider(root)));
        var started = TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        port = started.port();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aPageIsNeverSentAsItsSourceWithoutEngine() throws Exception {
        deploy();

        for (String page : List.of("/admin.jsp", "/doc.jspx")) {
            var response = get(page);
            assertEquals(500, response.statusCode(), page);
            assertFalse(response.body().contains("s3cr3t"), () -> page + " sent its source: " + response.body());
        }
        assertEquals("HTML", get("/page.html").body(), "the other files are still served");
    }

    @Test
    void aConstraintOnAPageStillAppliesWithoutEngine() throws Exception {
        deploy();

        var response = get("/secured/page.jsp");
        assertTrue(response.statusCode() == 401 || response.statusCode() == 403,
                () -> "answered " + response.statusCode() + ": " + response.body());
        assertFalse(response.body().contains("s3cr3t"), response::body);
    }
}

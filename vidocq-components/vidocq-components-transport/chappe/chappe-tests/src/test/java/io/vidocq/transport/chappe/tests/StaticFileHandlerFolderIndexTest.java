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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.files.StaticFileHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The index of a sub-folder of class path files (BUG-20261205-10). The router strips the trailing slash of a mounted
 * path, so the handler is asked for {@code docs}, which a class loader finds: it is the folder itself, empty in a
 * jar, a listing of another length than announced on disk.
 */
class StaticFileHandlerFolderIndexTest {

    private static final String DOCS = "<h1>docs</h1>";

    @TempDir
    private Path tmp;

    private final HttpClient client =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private URLClassLoader loader;
    private Server server;

    /** Where the class path files are. */
    enum ClassPath {
        JAR,
        JAR_WITHOUT_FOLDER_ENTRIES,
        FOLDER
    }

    @AfterEach
    void stop() throws IOException {
        if (server != null) server.stop();
        if (loader != null) loader.close();
    }

    @ParameterizedTest
    @EnumSource(ClassPath.class)
    void aSubFolderServesItsIndex(ClassPath classPath) throws Exception {
        start(classPath);

        for (String path : List.of("/site/docs/", "/site/docs")) {
            HttpResponse<String> response = get(path);
            assertEquals(200, response.statusCode(), path);
            assertEquals(DOCS, response.body(), path);
            assertEquals(
                    "text/html", response.headers().firstValue("Content-Type").orElse(null), path);
        }
    }

    @ParameterizedTest
    @EnumSource(ClassPath.class)
    void aSubFolderWithoutIndexIsNotFoundAndNotListed(ClassPath classPath) throws Exception {
        start(classPath);

        HttpResponse<String> response = get("/site/assets/");

        assertEquals(404, response.statusCode());
        assertFalse(response.body().contains("app.js"), response.body());
        assertEquals("let a;", get("/site/assets/app.js").body());
    }

    private void start(ClassPath classPath) throws IOException {
        loader = new URLClassLoader(new URL[] {classPath(classPath).toUri().toURL()}, null);
        var files = StaticFileHandler.builder()
                .addClasspath(loader, "static")
                .indexFiles(List.of("home.html", "index.html"))
                .build();
        server = Server.builder()
                .port(0)
                .handler(Router.builder().mount("/site", files).build())
                .build();
        server.start();
    }

    private Path classPath(ClassPath classPath) throws IOException {
        if (classPath == ClassPath.FOLDER) {
            Path docs = Files.createDirectories(tmp.resolve("classes/static/docs"));
            Files.writeString(docs.resolve("index.html"), DOCS);
            Path assets = Files.createDirectories(tmp.resolve("classes/static/assets"));
            Files.writeString(assets.resolve("app.js"), "let a;");
            return tmp.resolve("classes");
        }
        Path jar = tmp.resolve("app.jar");
        try (OutputStream out = Files.newOutputStream(jar);
                var entries = new JarOutputStream(out)) {
            if (classPath == ClassPath.JAR) {
                for (String folder : List.of("static/", "static/docs/", "static/assets/")) {
                    entries.putNextEntry(new JarEntry(folder));
                }
            }
            entries.putNextEntry(new JarEntry("static/docs/index.html"));
            entries.write(DOCS.getBytes(StandardCharsets.UTF_8));
            entries.putNextEntry(new JarEntry("static/assets/app.js"));
            entries.write("let a;".getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        // The timeout is what a wrong Content-Length runs into, not a measure of the server.
        var request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

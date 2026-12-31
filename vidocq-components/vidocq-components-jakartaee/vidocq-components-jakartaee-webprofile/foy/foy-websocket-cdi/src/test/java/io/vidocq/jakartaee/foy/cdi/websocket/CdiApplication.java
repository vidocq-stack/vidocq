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
package io.vidocq.jakartaee.foy.cdi.websocket;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.chappe.FoyChappeBoot;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;

import jakarta.servlet.ServletException;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** An application compiled in-process with the processors of Vauban and of Foy, then served on Vauban and Chappe. */
final class CdiApplication implements AutoCloseable {

    private final HttpClient http = HttpClient.newHttpClient();
    private final URLClassLoader loader;
    private final VaubanContainer container;
    private final FoyChappeBoot.Mounted mounted;
    private final Server server;

    /** @param sources the source of each class of the package {@code app}, by simple name */
    CdiApplication(Path root, Map<String, String> sources) throws IOException, ServletException {
        loader = new URLClassLoader(new URL[] {compile(root, sources).toUri().toURL()},
                CdiApplication.class.getClassLoader());
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            container = VaubanContainer.builder().classLoader(loader).scanClasspath().build();
            mounted = FoyChappeBoot.builder().beanManager(container.getBeanManager()).classLoader(loader)
                    .contextPath("/").build().orElseThrow();
        } finally {
            thread.setContextClassLoader(previous);
        }
        server = Server.builder().host("127.0.0.1").port(0).handler(mounted.handler()).build();
        server.start();
    }

    private static Path compile(Path root, Map<String, String> sources) throws IOException {
        Path classes = Files.createDirectories(root.resolve("classes"));
        List<Path> files = new ArrayList<>();
        for (var source : sources.entrySet()) {
            Path file = root.resolve("src/app").resolve(source.getKey() + ".java");
            Files.createDirectories(file.getParent());
            files.add(Files.writeString(file, "package app;\n" + source.getValue()));
        }
        List<File> path = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator, -1)) {
            path.add(new File(entry));
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            manager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            manager.setLocation(StandardLocation.SOURCE_OUTPUT,
                    List.of(Files.createDirectories(root.resolve("generated")).toFile()));
            manager.setLocation(StandardLocation.CLASS_PATH, path);
            manager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, path);
            boolean compiled = compiler.getTask(null, manager, diagnostics, List.of("-proc:full"), null,
                    manager.getJavaFileObjectsFromPaths(files)).call();
            assertTrue(compiled, () -> diagnostics.getDiagnostics().toString());
        }
        return classes;
    }

    int port() {
        return server.port();
    }

    /** A connection to {@code path}. */
    Client connect(String path) {
        var client = new Client();
        client.socket = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + server.port() + path), client).join();
        return client;
    }

    @Override
    public void close() throws IOException {
        http.shutdownNow();
        mounted.close();
        server.close();
        container.close();
        loader.close();
    }

    /** The client of one connection. */
    static final class Client implements WebSocket.Listener {

        private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        private WebSocket socket;

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            received.add(data.toString());
            webSocket.request(1);
            return null;
        }

        /** Sends a text and gives the answer. */
        String ask(String text) throws InterruptedException {
            socket.sendText(text, true).join();
            return String.valueOf(received.poll(10, TimeUnit.SECONDS));
        }

        void close() {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
        }
    }
}

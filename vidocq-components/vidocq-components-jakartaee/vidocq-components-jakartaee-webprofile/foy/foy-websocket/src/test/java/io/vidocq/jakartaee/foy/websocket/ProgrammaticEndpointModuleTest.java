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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;
import io.vidocq.jakartaee.foy.processor.FoyWebComponentProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.FindException;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A programmatic endpoint of a named application module whose package is open to no one, the way an application adds
 * one from a listener ({@code ServerEndpointConfig.Builder.create(Echo.class, "/echo")}): Foy's component registry
 * creates it from the companion the processor generated, never through the hidden-class or the reflective tier, which
 * need the package open to {@code io.vidocq.jakartaee.foy.core} (BUG-20261223-40).
 *
 * <p>The application, Foy's core and the APIs they read are defined in a layer of their own, as the runtime does: the
 * tests of this module run on the class path.
 */
class ProgrammaticEndpointModuleTest {

    private static final String MODULE = "test.endpoint";
    private static final String ENDPOINT = "app.Echo";
    private static final String SERVICE = "io.vidocq.jakartaee.foy.spi.gen.WebComponent";
    private static final String CORE = "io.vidocq.jakartaee.foy.core";

    @TempDir Path tmp;

    @Test
    void anEndpointOfAClosedPackageResolvesToItsGeneratedCompanion() throws Exception {
        ModuleLayer layer = applicationLayer(tmp);
        ClassLoader loader = layer.findLoader(MODULE);
        Class<?> endpoint = Class.forName(ENDPOINT, true, loader);
        Module core = layer.findModule(CORE).orElseThrow();
        assertFalse(endpoint.getModule().isOpen("app", core), "precondition: the package is not open to Foy");

        Class<?> registryType = Class.forName("io.vidocq.jakartaee.foy.internal.gen.WebComponentRegistry", true,
                core.getClassLoader());
        Object registry = registryType.getMethod("forClassLoader", ClassLoader.class).invoke(null, loader);
        Object component = registryType.getMethod("lookup", Class.class).invoke(registry, endpoint);
        Method newInstance = Class.forName(SERVICE, true, core.getClassLoader()).getMethod("newInstance");
        Object instance = newInstance.invoke(component);

        assertEquals("SERVICE_LOADER", registryType.getMethod("tierOf", Class.class).invoke(registry, endpoint)
                .toString());
        assertSame(endpoint, instance.getClass());
    }

    /** The three Java services of a client without a web application, on the module path. */
    @Test
    @Timeout(60)
    void anAnnotatedClientOfAClosedPackageConnects() throws Exception {
        ModuleLayer layer = applicationLayer(tmp);
        ClassLoader loader = layer.findLoader(MODULE);
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        try (var server = Server.builder().host("127.0.0.1").port(0)
                .handler(Router.builder().add(WebSocketRoutes.webSocket("/", new WebSocketHandler() {
                    @Override
                    public void onOpen(WebSocket ws, Request handshake) throws IOException {
                        ws.sendText("welcome");
                    }
                })).build()).build()) {
            server.start();
            Thread.currentThread().setContextClassLoader(loader);

            Object heard = Class.forName("app.Main", true, loader).getMethod("firstMessage", URI.class)
                    .invoke(null, URI.create("ws://127.0.0.1:" + server.port() + "/"));

            assertEquals("welcome", heard);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    /**
     * Compiles the application module with Foy's processor, declares the providers it generated as the build does
     * ({@code vidocq:module-provides}), and defines the layer of the application and Foy's core.
     */
    private static ModuleLayer applicationLayer(Path tmp) throws IOException {
        List<Path> modules = explicitModulesOfTheClassPath();
        Path src = Files.createDirectories(tmp.resolve("src/app"));
        Files.writeString(src.resolve("Echo.java"), """
                package app;
                public class Echo extends jakarta.websocket.Endpoint {
                    @Override
                    public void onOpen(jakarta.websocket.Session session, jakarta.websocket.EndpointConfig config) {
                        // nothing to do
                    }
                }
                """);
        Files.writeString(src.resolve("Hearer.java"), """
                package app;
                import jakarta.websocket.*;
                @ClientEndpoint
                public class Hearer {
                    static final java.util.concurrent.CompletableFuture<String> FIRST = new java.util.concurrent.CompletableFuture<>();
                    @OnMessage
                    public void message(String message) {
                        FIRST.complete(message);
                    }
                }
                """);
        Files.writeString(src.resolve("Main.java"), """
                package app;
                import jakarta.websocket.*;
                public class Main {
                    public static String firstMessage(java.net.URI uri) throws Exception {
                        var container = ContainerProvider.getWebSocketContainer();
                        try (Session session = container.connectToServer(Hearer.class, uri)) {
                            return Hearer.FIRST.get(30, java.util.concurrent.TimeUnit.SECONDS);
                        }
                    }
                }
                """);
        String requires = "module " + MODULE + " { requires jakarta.websocket; requires io.vidocq.jakartaee.foy.api; exports app;";
        Path probe = compile(tmp.resolve("probe"), src, modules, requires + " }");
        Path services = probe.resolve("META-INF/services/" + SERVICE);
        List<String> generated = Files.exists(services)
                ? Files.readAllLines(services).stream().filter(l -> !l.isBlank()).toList() : List.of();
        String provides = generated.isEmpty() ? "" : " provides " + SERVICE + " with " + String.join(", ", generated) + ";";
        Path app = compile(tmp.resolve("app"), src, modules, requires + provides + " }");

        List<Path> path = new ArrayList<>(modules);
        path.addFirst(app);
        Configuration configuration = ModuleLayer.boot().configuration()
                .resolve(ModuleFinder.of(path.toArray(Path[]::new)), ModuleFinder.of(),
                        Set.of(MODULE, CORE, "io.vidocq.jakartaee.foy.chappe", "io.vidocq.jakartaee.foy.websocket"));
        return ModuleLayer.defineModulesWithOneLoader(configuration, List.of(ModuleLayer.boot()),
                ClassLoader.getPlatformClassLoader()).layer();
    }

    private static Path compile(Path out, Path sources, List<Path> modules, String descriptor) throws IOException {
        Path classes = Files.createDirectories(out.resolve("classes"));
        Path info = Files.writeString(Files.createDirectories(out.resolve("src")).resolve("module-info.java"),
                descriptor);
        List<File> files = new ArrayList<>();
        files.add(info.toFile());
        try (var walk = Files.walk(sources)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(p -> files.add(p.toFile()));
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            fileManager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            fileManager.setLocation(StandardLocation.SOURCE_OUTPUT,
                    List.of(Files.createDirectories(out.resolve("generated")).toFile()));
            fileManager.setLocationFromPaths(StandardLocation.MODULE_PATH, modules);
            var task = compiler.getTask(null, fileManager, diagnostics, List.of("-proc:full"), null,
                    fileManager.getJavaFileObjectsFromFiles(files));
            task.setProcessors(List.of(new FoyWebComponentProcessor()));
            boolean compiled = task.call();
            assertTrue(compiled, diagnostics.getDiagnostics().toString());
        }
        return classes;
    }

    /** The entries of the class path that are explicit modules: Foy's, Chappe's and the Jakarta APIs. */
    private static List<Path> explicitModulesOfTheClassPath() {
        List<Path> modules = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator, -1)) {
            if (entry.isBlank()) {
                continue;
            }
            Path path = Path.of(entry);
            try {
                if (ModuleFinder.of(path).findAll().stream().map(ModuleReference::descriptor)
                        .anyMatch(d -> !d.isAutomatic())) {
                    modules.add(path);
                }
            } catch (FindException _) {
                // neither a module nor a jar an automatic module can come from: not one of the modules looked for
            }
        }
        return modules;
    }
}

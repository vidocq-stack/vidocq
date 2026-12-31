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
package io.vidocq.jakartaee.cassini.tests.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * {@code SeBootstrap.start} on a class path, where only {@code META-INF/services} is read, for the Cassini modules that
 * bring a {@code RuntimeDelegate}, in several orders (BUG-20261204-41). Each class path gets a class loader of its
 * own: the {@code RuntimeDelegate} found first is kept for the life of the Jakarta REST API classes.
 */
class SeBootstrapOnTheClassPathTest {

    private static final String JDK = "sun.net.httpserver.HttpServerImpl";
    private static final String CHAPPE = "io.vidocq.transport.chappe.core.ChappeServer";

    /** The modules with a {@code RuntimeDelegate}, and the CDI ones: no container runs here. */
    private static final List<String> NOT_BY_DEFAULT = List.of(
            "cassini-chappe", "cassini-jdk-http", "cassini-servlet", "cassini-client", "cassini-cdi", "cassini-cdi-vauban");

    @jakarta.ws.rs.Path("hello")
    public static class HelloResource {
        @GET
        public String hello() {
            return "hello";
        }
    }

    public static class HelloApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(HelloResource.class);
        }
    }

    /** Runs in the class loader of the class path under test: the class of the server, and what it answers. */
    public static final class StartAndGet implements Callable<List<String>> {
        @Override
        public List<String> call() throws Exception {
            SeBootstrap.Configuration config = SeBootstrap.Configuration.builder()
                    .port(SeBootstrap.Configuration.FREE_PORT)
                    .build();
            SeBootstrap.Instance instance = SeBootstrap.start(HelloApplication.class, config)
                    .toCompletableFuture()
                    .get(30, TimeUnit.SECONDS);
            try (HttpClient client = HttpClient.newHttpClient()) {
                URI hello = URI.create("http://127.0.0.1:" + instance.configuration().port() + "/hello");
                String body = client.send(HttpRequest.newBuilder(hello).build(), HttpResponse.BodyHandlers.ofString())
                        .body();
                return List.of(instance.unwrap(Object.class).getClass().getName(), body);
            } finally {
                instance.stop().toCompletableFuture().get(30, TimeUnit.SECONDS);
            }
        }
    }

    /** The class path of this test, {@code modules} first, in that order, without the others {@link #NOT_BY_DEFAULT}. */
    private static URL[] classPath(List<String> modules) throws Exception {
        List<String> entries = Arrays.asList(System.getProperty("java.class.path").split(File.pathSeparator));
        List<String> ordered = new ArrayList<>();
        for (String module : modules) {
            List<String> found = entries.stream().filter(entry -> isOf(module, entry)).toList();
            assertEquals(1, found.size(), () -> module + " in " + entries);
            ordered.addAll(found);
        }
        entries.stream()
                .filter(entry -> NOT_BY_DEFAULT.stream().noneMatch(module -> isOf(module, entry)))
                .forEach(ordered::add);
        List<URL> urls = new ArrayList<>();
        for (String entry : ordered) {
            urls.add(Path.of(entry).toUri().toURL());
        }
        return urls.toArray(URL[]::new);
    }

    /** Whether {@code entry} is the jar or the {@code target/classes} of the Cassini module {@code module}. */
    private static boolean isOf(String module, String entry) {
        return entry.contains(File.separator + module + File.separator);
    }

    @ParameterizedTest
    @CsvSource({
        "cassini-jdk-http, " + JDK,
        "cassini-chappe, " + CHAPPE,
        // A delegate without a server of its own hands the start over to the transport, wherever it stands.
        "cassini-client cassini-jdk-http, " + JDK,
        "cassini-jdk-http cassini-client, " + JDK,
        "cassini-servlet cassini-jdk-http, " + JDK,
        "cassini-client cassini-servlet cassini-chappe, " + CHAPPE,
        // Two transports: the first of the class path.
        "cassini-chappe cassini-jdk-http, " + CHAPPE,
        "cassini-jdk-http cassini-chappe, " + JDK,
        "cassini-client cassini-chappe cassini-jdk-http, " + CHAPPE
    })
    void theTransportOfTheClassPathStartsTheApplication(String modules, String server) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (URLClassLoader loader =
                new URLClassLoader(classPath(List.of(modules.split(" "))), ClassLoader.getPlatformClassLoader())) {
            thread.setContextClassLoader(loader);
            Object start = loader.loadClass(StartAndGet.class.getName()).getDeclaredConstructor().newInstance();
            assertTrue(start instanceof Callable<?>, "the JDK types are shared");
            assertEquals(List.of(server, "hello"), ((Callable<?>) start).call());
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}

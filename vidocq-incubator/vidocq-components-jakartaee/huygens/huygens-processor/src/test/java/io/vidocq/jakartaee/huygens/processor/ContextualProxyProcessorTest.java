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
package io.vidocq.jakartaee.huygens.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.spi.ContextRunner;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider;
import jakarta.enterprise.concurrent.ContextService;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@link ContextualProxyProcessor}: the sources are compiled in-process with
 * {@code javax.tools}, then the generated classes are loaded and run. The module
 * tests compile a named module to check the NOTE about the {@code provides} line.
 */
class ContextualProxyProcessorTest {

    private static final String PROVIDER_SERVICE = "io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider";

    @TempDir
    Path tmp;

    // --- harness -------------------------------------------------------------

    /** The result of a compilation: success, diagnostics, class output, generated sources. */
    private record CompileResult(boolean success, List<Diagnostic<? extends JavaFileObject>> diagnostics,
            Path out, Path gen) {
    }

    /** A {@link ContextRunner} that records the scopes entered and carries properties. */
    private static final class RecordingRunner implements ContextRunner {
        final List<String> events = new ArrayList<>();
        final Map<String, String> properties;

        RecordingRunner(Map<String, String> properties) {
            this.properties = properties;
        }

        @Override
        public Scope enter() {
            events.add("enter");
            return () -> events.add("close");
        }

        @Override
        public Map<String, String> executionProperties() {
            return properties;
        }
    }

    private CompileResult compile(Map<String, String> sources) throws Exception {
        Path src = tmp.resolve("src");
        writeAll(src, sources);
        return run(src, false);
    }

    private CompileResult compileModule(Map<String, String> sources) throws Exception {
        Path modules = tmp.resolve("modules");
        writeAll(modules, sources);
        return run(modules, true);
    }

    private void writeAll(Path root, Map<String, String> sources) throws IOException {
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = root.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue(), StandardCharsets.UTF_8);
        }
    }

    private CompileResult run(Path sourceRoot, boolean module) throws Exception {
        // Hand javac canonical paths: in multi-module mode javac 25 crashes with an NPE in
        // Enter.visitTopLevel (visiblePackages is null) when a processor generates sources
        // into a SOURCE_OUTPUT reached through a symlink, as the @TempDir is on macOS
        // (/var -> /private/var). Any source-generating processor triggers the crash, not
        // only this one, and no processor code runs when it happens: the harness
        // canonicalizes the paths it gives to the file manager.
        sourceRoot = sourceRoot.toRealPath();
        Path root = tmp.toRealPath();
        Path out = Files.createDirectories(root.resolve("out-" + (module ? "module" : "class")));
        Path gen = Files.createDirectories(root.resolve("gen-" + (module ? "module" : "class")));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean success;
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(out));
            fileManager.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, List.of(gen));
            if (module) {
                fileManager.setLocationFromPaths(StandardLocation.MODULE_SOURCE_PATH, List.of(sourceRoot));
                fileManager.setLocationFromPaths(StandardLocation.MODULE_PATH, List.of(jarOf(ContextService.class),
                        jarOf(ContextualProxyProvider.class)));
            } else {
                fileManager.setLocationFromPaths(StandardLocation.CLASS_PATH,
                        List.of(jarOf(ContextService.class), jarOf(ContextualProxyProvider.class)));
            }
            List<Path> units;
            try (Stream<Path> files = Files.walk(sourceRoot)) {
                units = files.filter(f -> f.toString().endsWith(".java")).sorted().toList();
            }
            var task = compiler.getTask(null, fileManager, diagnostics, List.of(), null,
                    fileManager.getJavaFileObjectsFromPaths(units));
            task.setProcessors(List.of(new ContextualProxyProcessor()));
            success = task.call();
        }
        return new CompileResult(success, diagnostics.getDiagnostics(), out, gen);
    }

    /** The jar or classes folder a class was loaded from. */
    private static Path jarOf(Class<?> type) throws URISyntaxException {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static URLClassLoader loader(CompileResult result) throws IOException {
        return new URLClassLoader("huygens-processor-test", new URL[] {result.out().toUri().toURL()},
                ContextualProxyProcessorTest.class.getClassLoader());
    }

    private static ContextualProxyProvider provider(URLClassLoader loader, String packageName) throws Exception {
        return (ContextualProxyProvider) loader.loadClass(packageName + "._HuygensContextualProxies")
                .getDeclaredConstructor().newInstance();
    }

    private static List<Path> generatedSources(CompileResult result) throws IOException {
        try (Stream<Path> files = Files.walk(result.gen())) {
            return files.filter(f -> f.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String diagnostics(CompileResult result) {
        StringBuilder message = new StringBuilder();
        for (Diagnostic<? extends JavaFileObject> diagnostic : result.diagnostics()) {
            message.append(diagnostic.getKind()).append(": ")
                    .append(diagnostic.getMessage(null)).append('\n');
        }
        return message.toString();
    }

    private static boolean noWarnings(CompileResult result) {
        return result.diagnostics().stream()
                .noneMatch(d -> d.getKind() == Diagnostic.Kind.WARNING || d.getKind() == Diagnostic.Kind.NOTE);
    }

    // --- tests ---------------------------------------------------------------

    @Test
    void literalCallSiteGivesAProxy() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Greeting.java", """
                        package demo;
                        public interface Greeting { String greet(String name); }
                        """,
                "demo/Farewell.java", """
                        package demo;
                        public interface Farewell { String farewell(String name); }
                        """,
                "demo/Greeter.java", """
                        package demo;
                        public class Greeter implements Greeting, Farewell {
                            public String greet(String name) { return "Hello, " + name; }
                            public String farewell(String name) { return "Goodbye, " + name; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        import java.util.Map;
                        public class CallSites {
                            public Object twoArg(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                            public Object withProperties(ContextService context, Object instance,
                                    Map<String, String> props) {
                                return context.createContextualProxy(instance, props, Farewell.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        // The services file lists the generated provider of the package.
        Path services = result.out().resolve("META-INF/services/" + PROVIDER_SERVICE);
        assertTrue(Files.exists(services), "no services file in " + result.out());
        assertEquals("demo._HuygensContextualProxies\n", Files.readString(services));

        // Each forwarding method enters the context.
        boolean entersContext = false;
        for (Path generated : generatedSources(result)) {
            if (Files.readString(generated).contains("try (var scope = context.enter())")) {
                entersContext = true;
            }
        }
        assertTrue(entersContext, "no generated forwarding method enters the context");

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> greeting = loader.loadClass("demo.Greeting");
            Class<?> farewell = loader.loadClass("demo.Farewell");
            Object instance = loader.loadClass("demo.Greeter").getDeclaredConstructor().newInstance();

            // The two-argument form.
            RecordingRunner runner = new RecordingRunner(Map.of("vendor_a.key", "value"));
            Object proxy = provider.create(List.of(greeting), instance, runner);
            assertEquals("Hello, World", greeting.getMethod("greet", String.class).invoke(proxy, "World"));
            assertEquals(List.of("enter", "close"), runner.events);
            // The generated proxy carries the execution properties of the call.
            assertEquals(Map.of("vendor_a.key", "value"), ((ContextualProxyInfo) proxy).executionProperties());

            // The properties form.
            RecordingRunner runner2 = new RecordingRunner(Map.of());
            Object proxy2 = provider.create(List.of(farewell), instance, runner2);
            assertEquals("Goodbye, World", farewell.getMethod("farewell", String.class).invoke(proxy2, "World"));
            assertEquals(List.of("enter", "close"), runner2.events);

            // A list no generated class covers is left to the other providers.
            assertNull(provider.create(List.of(String.class), instance, runner2));
        }
    }

    @Test
    void variableClassGivesNoProxyAndNoError() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Greeting.java", """
                        package demo;
                        public interface Greeting { String greet(String name); }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object variable(ContextService context, Object instance, Class<?> intf) {
                                return context.createContextualProxy(instance, intf);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(noWarnings(result), diagnostics(result));
        assertTrue(generatedSources(result).isEmpty(), "no proxy is generated for a variable class");
    }

    @Test
    void inheritedAndGenericMethodsAreImplemented() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Repository.java", """
                        package demo;
                        public interface Repository<T> { T find(String id); }
                        """,
                "demo/StringRepository.java", """
                        package demo;
                        public interface StringRepository extends Repository<String> { }
                        """,
                "demo/RepoImpl.java", """
                        package demo;
                        public class RepoImpl implements StringRepository {
                            public String find(String id) { return "found:" + id; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object proxy(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, StringRepository.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> stringRepository = loader.loadClass("demo.StringRepository");
            Object instance = loader.loadClass("demo.RepoImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            Object proxy = provider.create(List.of(stringRepository), instance, runner);

            // The inherited generic method is implemented with the substituted signature.
            assertEquals("found:42", stringRepository.getMethod("find", String.class).invoke(proxy, "42"));
            assertEquals(List.of("enter", "close"), runner.events);
        }
    }

    @Test
    void defaultMethodsAreForwarded() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Named.java", """
                        package demo;
                        public interface Named { default String name() { return "default"; } }
                        """,
                "demo/NamedImpl.java", """
                        package demo;
                        public class NamedImpl implements Named {
                            public String name() { return "instance"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object proxy(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Named.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> named = loader.loadClass("demo.Named");
            Object instance = loader.loadClass("demo.NamedImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            Object proxy = provider.create(List.of(named), instance, runner);

            // Forwarded to the instance, not run as the proxy's own default method.
            assertEquals("instance", named.getMethod("name").invoke(proxy));
            assertEquals(List.of("enter", "close"), runner.events);
        }
    }

    @Test
    void nestedAndSameSimpleNameInterfacesDoNotCollide() throws Exception {
        CompileResult result = compile(Map.of(
                "a/Widget.java", """
                        package a;
                        public interface Widget { String a(); }
                        """,
                "b/Widget.java", """
                        package b;
                        public interface Widget { String b(); }
                        """,
                "c/Outer.java", """
                        package c;
                        public class Outer { public interface Inner { String c(); } }
                        """,
                "a/WidgetImpl.java", """
                        package a;
                        public class WidgetImpl implements Widget { public String a() { return "a"; } }
                        """,
                "b/WidgetImpl.java", """
                        package b;
                        public class WidgetImpl implements Widget { public String b() { return "b"; } }
                        """,
                "c/InnerImpl.java", """
                        package c;
                        public class InnerImpl implements Outer.Inner { public String c() { return "c"; } }
                        """,
                "d/CallSites.java", """
                        package d;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object w1(ContextService ctx, Object i) {
                                return ctx.createContextualProxy(i, a.Widget.class);
                            }
                            public Object w2(ContextService ctx, Object i) {
                                return ctx.createContextualProxy(i, b.Widget.class);
                            }
                            public Object w3(ContextService ctx, Object i) {
                                return ctx.createContextualProxy(i, c.Outer.Inner.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        // Three proxy classes and one provider, all with distinct names in the package.
        List<String> names = new ArrayList<>();
        for (Path generated : generatedSources(result)) {
            if (generated.getParent().endsWith(Path.of("d"))) {
                names.add(generated.getFileName().toString());
            }
        }
        assertEquals(4, names.size(), names.toString());
        assertEquals(4, new HashSet<>(names).size(), names.toString());

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "d");
            RecordingRunner runner = new RecordingRunner(Map.of());
            Object instanceA = loader.loadClass("a.WidgetImpl").getDeclaredConstructor().newInstance();
            Object instanceB = loader.loadClass("b.WidgetImpl").getDeclaredConstructor().newInstance();
            Object instanceC = loader.loadClass("c.InnerImpl").getDeclaredConstructor().newInstance();

            Class<?> widgetA = loader.loadClass("a.Widget");
            Class<?> widgetB = loader.loadClass("b.Widget");
            Class<?> inner = loader.loadClass("c.Outer$Inner");

            Object proxyA = provider.create(List.of(widgetA), instanceA, runner);
            Object proxyB = provider.create(List.of(widgetB), instanceB, runner);
            Object proxyC = provider.create(List.of(inner), instanceC, runner);

            assertEquals("a", widgetA.getMethod("a").invoke(proxyA));
            assertEquals("b", widgetB.getMethod("b").invoke(proxyB));
            assertEquals("c", inner.getMethod("c").invoke(proxyC));
        }
    }

    @Test
    void packagePrivateInterfaceOfAnotherPackageIsLeftToTheFallback() throws Exception {
        CompileResult result = compile(Map.of(
                "p2/Hidden.java", """
                        package p2;
                        interface Hidden { String hide(); }
                        """,
                "p2/HiddenImpl.java", """
                        package p2;
                        public class HiddenImpl implements Hidden { public String hide() { return "hidden"; } }
                        """,
                "p1/Call.java", """
                        package p1;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class Call {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, p2.Hidden.class);
                            }
                        }
                        """));
        // javac itself refuses the call site: the interface is not accessible from p1.
        assertFalse(result.success(), diagnostics(result));
        // The processor generates nothing for it: the runtime fallback serves it.
        assertTrue(generatedSources(result).isEmpty(), "a proxy was generated for an inaccessible interface");
        // The type exists, it is just not accessible: no unresolved warning either.
        assertTrue(noWarnings(result), diagnostics(result));
    }

    @Test
    void unresolvedInterfaceWarnsAtTheEnd() throws Exception {
        CompileResult result = compile(Map.of(
                "p1/Call.java", """
                        package p1;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class Call {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, p2.Missing.class);
                            }
                        }
                        """));
        // javac itself refuses the call site: the interface does not exist.
        assertFalse(result.success(), diagnostics(result));
        // The processor warns at the end of the processing.
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(null).contains("Missing")), diagnostics(result));
    }

    @Test
    void namedModuleWithoutProvidesPrintsTheLineToAdd() throws Exception {
        CompileResult result = compileModule(Map.of(
                "m.app/module-info.java", """
                        module m.app {
                            requires jakarta.concurrency;
                            requires io.vidocq.jakartaee.huygens.core;
                        }
                        """,
                "m.app/p/Greeting.java", """
                        package p;
                        public interface Greeting { String greet(String name); }
                        """,
                "m.app/p/Call.java", """
                        package p;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class Call {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.NOTE
                && d.getMessage(null).contains("provides " + PROVIDER_SERVICE + " with p._HuygensContextualProxies;")),
                diagnostics(result));
    }

    @Test
    void namedModuleWithProvidesStaysSilent() throws Exception {
        CompileResult result = compileModule(Map.of(
                "m.app/module-info.java", """
                        module m.app {
                            requires jakarta.concurrency;
                            requires io.vidocq.jakartaee.huygens.core;
                            provides io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider
                                    with p._HuygensContextualProxies;
                        }
                        """,
                "m.app/p/Greeting.java", """
                        package p;
                        public interface Greeting { String greet(String name); }
                        """,
                "m.app/p/Call.java", """
                        package p;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class Call {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(noWarnings(result), diagnostics(result));
    }

    @Test
    void genericInterfacesGenerateARunnableProxy() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Box.java", """
                        package demo;
                        public interface Box<T> {
                            T get();
                            void put(T value);
                        }
                        """,
                "demo/StringBox.java", """
                        package demo;
                        public class StringBox implements Box<String> {
                            private String value = "initial";
                            public String get() { return value; }
                            public void put(String value) { this.value = value; }
                        }
                        """,
                "demo/LengthFunction.java", """
                        package demo;
                        import java.util.function.Function;
                        public class LengthFunction implements Function<String, Integer> {
                            public Integer apply(String s) { return s.length(); }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        import java.util.function.Function;
                        public class CallSites {
                            public Object box(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Box.class);
                            }
                            public Object function(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Function.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");

            Class<?> box = loader.loadClass("demo.Box");
            Object boxInstance = loader.loadClass("demo.StringBox").getDeclaredConstructor().newInstance();
            RecordingRunner boxRunner = new RecordingRunner(Map.of());
            Object boxProxy = provider.create(List.of(box), boxInstance, boxRunner);

            // The generic methods are implemented with their erased signatures.
            assertEquals("initial", box.getMethod("get").invoke(boxProxy));
            box.getMethod("put", Object.class).invoke(boxProxy, "changed");
            assertEquals("changed", box.getMethod("get").invoke(boxProxy));
            assertEquals(List.of("enter", "close", "enter", "close", "enter", "close"), boxRunner.events);

            Object functionInstance = loader.loadClass("demo.LengthFunction").getDeclaredConstructor().newInstance();
            RecordingRunner functionRunner = new RecordingRunner(Map.of());
            Object functionProxy = provider.create(List.of(Function.class), functionInstance, functionRunner);

            assertEquals(5, Function.class.getMethod("apply", Object.class).invoke(functionProxy, "hello"));
            assertEquals(List.of("enter", "close"), functionRunner.events);
        }
    }

    @Test
    void parametersNamedLikeTheGeneratedFieldsDoNotShadowThem() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Tricky.java", """
                        package demo;
                        public interface Tricky {
                            String echo(String instance);
                            String echoContext(String context);
                            String echoScope(String scope);
                        }
                        """,
                "demo/TrickyImpl.java", """
                        package demo;
                        public class TrickyImpl implements Tricky {
                            public String echo(String instance) { return "echo:" + instance; }
                            public String echoContext(String context) { return "ctx:" + context; }
                            public String echoScope(String scope) { return "scope:" + scope; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Tricky.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> tricky = loader.loadClass("demo.Tricky");
            Object instance = loader.loadClass("demo.TrickyImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());
            Object proxy = provider.create(List.of(tricky), instance, runner);

            // The calls reach the instance, not the parameters of the same names.
            assertEquals("echo:a", tricky.getMethod("echo", String.class).invoke(proxy, "a"));
            assertEquals("ctx:b", tricky.getMethod("echoContext", String.class).invoke(proxy, "b"));
            assertEquals("scope:c", tricky.getMethod("echoScope", String.class).invoke(proxy, "c"));
            assertEquals(List.of("enter", "close", "enter", "close", "enter", "close"), runner.events);
        }
    }

    @Test
    void objectMethodsAreForwardedToTheInstanceWithoutTheContext() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Greeting.java", """
                        package demo;
                        public interface Greeting { String greet(String name); }
                        """,
                "demo/Greeter.java", """
                        package demo;
                        public class Greeter implements Greeting {
                            public String greet(String name) { return "Hello, " + name; }
                            @Override public String toString() { return "Greeter"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> greeting = loader.loadClass("demo.Greeting");
            Object instance = loader.loadClass("demo.Greeter").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());
            Object proxy = provider.create(List.of(greeting), instance, runner);

            // An interface method still runs in the context.
            assertEquals("Hello, World", greeting.getMethod("greet", String.class).invoke(proxy, "World"));
            assertEquals(List.of("enter", "close"), runner.events);

            // equals, hashCode and toString reach the instance without entering the context.
            runner.events.clear();
            assertEquals("Greeter", proxy.toString());
            assertEquals(instance.hashCode(), proxy.hashCode());
            assertTrue(proxy.equals(instance));
            assertTrue(runner.events.isEmpty(), "the Object methods entered the context: " + runner.events);
        }
    }

    @Test
    void anInterfaceRedeclaringAnInheritedGenericMethodCompiles() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/StringConsumer.java", """
                        package demo;
                        public interface StringConsumer extends java.util.function.Consumer<String> {
                            @Override void accept(String value);
                        }
                        """,
                "demo/StringConsumerImpl.java", """
                        package demo;
                        public class StringConsumerImpl implements StringConsumer {
                            public String recorded;
                            public void accept(String value) { recorded = value; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object make(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, StringConsumer.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> stringConsumer = loader.loadClass("demo.StringConsumer");
            Object instance = loader.loadClass("demo.StringConsumerImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());
            Object proxy = provider.create(List.of(stringConsumer), instance, runner);

            // A single accept method, forwarded to the instance in the context.
            stringConsumer.getMethod("accept", String.class).invoke(proxy, "x");
            assertEquals("x", loader.loadClass("demo.StringConsumerImpl").getField("recorded").get(instance));
            assertEquals(List.of("enter", "close"), runner.events);
        }
    }

    @Test
    void aSealedInterfaceIsLeftToTheFallback() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Shape.java", """
                        package demo;
                        public sealed interface Shape permits Circle { String name(); }
                        """,
                "demo/Circle.java", """
                        package demo;
                        public non-sealed interface Circle extends Shape { }
                        """,
                "demo/CircleImpl.java", """
                        package demo;
                        public class CircleImpl implements Circle {
                            public String name() { return "circle"; }
                        }
                        """,
                "demo/Greeting.java", """
                        package demo;
                        public interface Greeting { String greet(String name); }
                        """,
                "demo/Greeter.java", """
                        package demo;
                        public class Greeter implements Greeting {
                            public String greet(String name) { return "Hello, " + name; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object shape(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Shape.class);
                            }
                            public Object greeting(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                        }
                        """));
        // A sealed interface cannot be implemented by the generated class: it is skipped,
        // the build succeeds and the reflective fallback serves the call at runtime.
        assertTrue(result.success(), diagnostics(result));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(null).contains("sealed") && d.getMessage(null).contains("fallback")),
                diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            RecordingRunner runner = new RecordingRunner(Map.of());

            Class<?> shape = loader.loadClass("demo.Shape");
            Object circle = loader.loadClass("demo.CircleImpl").getDeclaredConstructor().newInstance();
            assertNull(provider.create(List.of(shape), circle, runner));

            Class<?> greeting = loader.loadClass("demo.Greeting");
            Object greeter = loader.loadClass("demo.Greeter").getDeclaredConstructor().newInstance();
            Object proxy = provider.create(List.of(greeting), greeter, runner);
            assertEquals("Hello, World", greeting.getMethod("greet", String.class).invoke(proxy, "World"));
        }
    }

    @Test
    void aUserExecutionPropertiesMethodIsLeftToTheFallback() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/WithProps.java", """
                        package demo;
                        public interface WithProps {
                            String name();
                            String executionProperties();
                        }
                        """,
                "demo/WithPropsImpl.java", """
                        package demo;
                        public class WithPropsImpl implements WithProps {
                            public String name() { return "named"; }
                            public String executionProperties() { return "user"; }
                        }
                        """,
                "demo/Greeting.java", """
                        package demo;
                        public interface Greeting { String greet(String name); }
                        """,
                "demo/Greeter.java", """
                        package demo;
                        public class Greeter implements Greeting {
                            public String greet(String name) { return "Hello, " + name; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object withProps(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, WithProps.class);
                            }
                            public Object greeting(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Greeting.class);
                            }
                        }
                        """));
        // A user method executionProperties() clashes with the one of ContextualProxyInfo:
        // the proxy is skipped with a warning and the fallback serves the call.
        assertTrue(result.success(), diagnostics(result));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(null).contains("executionProperties") && d.getMessage(null).contains("fallback")),
                diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            RecordingRunner runner = new RecordingRunner(Map.of());

            Class<?> withProps = loader.loadClass("demo.WithProps");
            Object withPropsInstance = loader.loadClass("demo.WithPropsImpl").getDeclaredConstructor().newInstance();
            assertNull(provider.create(List.of(withProps), withPropsInstance, runner));

            Class<?> greeting = loader.loadClass("demo.Greeting");
            Object greeter = loader.loadClass("demo.Greeter").getDeclaredConstructor().newInstance();
            Object proxy = provider.create(List.of(greeting), greeter, runner);
            assertEquals("Hello, World", greeting.getMethod("greet", String.class).invoke(proxy, "World"));
        }
    }

    @Test
    void covariantReturnInASubInterfaceKeepsTheProxy() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Base.java", """
                        package demo;
                        public interface Base { Object get(); }
                        """,
                "demo/Text.java", """
                        package demo;
                        public interface Text extends Base { @Override String get(); }
                        """,
                "demo/TextImpl.java", """
                        package demo;
                        public class TextImpl implements Text {
                            public String get() { return "text"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object textOnly(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Text.class);
                            }
                            public Object baseAndText(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Base.class, Text.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(noWarnings(result), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> base = loader.loadClass("demo.Base");
            Class<?> text = loader.loadClass("demo.Text");
            Object instance = loader.loadClass("demo.TextImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            // The sub-interface method wins, for the sub-interface alone and for the list of both.
            Object textProxy = provider.create(List.of(text), instance, runner);
            assertNotNull(textProxy);
            assertEquals("text", text.getMethod("get").invoke(textProxy));
            Object bothProxy = provider.create(List.of(base, text), instance, runner);
            assertNotNull(bothProxy);
            assertEquals("text", text.getMethod("get").invoke(bothProxy));
            assertEquals("text", base.getMethod("get").invoke(bothProxy));
            assertEquals(List.of("enter", "close", "enter", "close", "enter", "close"), runner.events);
        }
    }

    @Test
    void narrowedThrowsInASubInterfaceKeepsTheProxy() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/Base.java", """
                        package demo;
                        public interface Base { Object get() throws java.io.IOException; }
                        """,
                "demo/Text.java", """
                        package demo;
                        public interface Text extends Base { @Override String get(); }
                        """,
                "demo/TextImpl.java", """
                        package demo;
                        public class TextImpl implements Text {
                            public String get() { return "text"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object textOnly(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Text.class);
                            }
                            public Object baseAndText(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, Base.class, Text.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(noWarnings(result), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> base = loader.loadClass("demo.Base");
            Class<?> text = loader.loadClass("demo.Text");
            Object instance = loader.loadClass("demo.TextImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            Object textProxy = provider.create(List.of(text), instance, runner);
            assertNotNull(textProxy);
            assertEquals("text", text.getMethod("get").invoke(textProxy));
            Object bothProxy = provider.create(List.of(base, text), instance, runner);
            assertNotNull(bothProxy);
            assertEquals("text", base.getMethod("get").invoke(bothProxy));
        }
    }

    @Test
    void diamondOverrideWinsWhicheverIsSeenFirst() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/B.java", """
                        package demo;
                        public interface B { Object get(); }
                        """,
                "demo/C.java", """
                        package demo;
                        public interface C extends B { @Override String get(); }
                        """,
                "demo/A1.java", """
                        package demo;
                        public interface A1 extends B, C { }
                        """,
                "demo/A2.java", """
                        package demo;
                        public interface A2 extends C, B { }
                        """,
                "demo/AImpl.java", """
                        package demo;
                        public class AImpl implements A1, A2 {
                            public String get() { return "a"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object first(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, A1.class);
                            }
                            public Object second(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, A2.class);
                            }
                        }
                        """));
        assertTrue(result.success(), diagnostics(result));
        assertTrue(noWarnings(result), diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> a1 = loader.loadClass("demo.A1");
            Class<?> a2 = loader.loadClass("demo.A2");
            Object instance = loader.loadClass("demo.AImpl").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            // A1 extends B, C sees the super method first; A2 extends C, B sees the override first.
            Object proxy1 = provider.create(List.of(a1), instance, runner);
            assertNotNull(proxy1);
            assertEquals("a", a1.getMethod("get").invoke(proxy1));
            Object proxy2 = provider.create(List.of(a2), instance, runner);
            assertNotNull(proxy2);
            assertEquals("a", a2.getMethod("get").invoke(proxy2));
        }
    }

    @Test
    void unrelatedInterfacesWithDifferentTypesStillConflict() throws Exception {
        CompileResult result = compile(Map.of(
                "demo/I1.java", """
                        package demo;
                        public interface I1 { Object get(); }
                        """,
                "demo/I2.java", """
                        package demo;
                        public interface I2 { String get(); }
                        """,
                "demo/Both.java", """
                        package demo;
                        public class Both implements I1, I2 {
                            public String get() { return "both"; }
                        }
                        """,
                "demo/CallSites.java", """
                        package demo;
                        import jakarta.enterprise.concurrent.ContextService;
                        public class CallSites {
                            public Object conflicting(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, I1.class, I2.class);
                            }
                            public Object single(ContextService context, Object instance) {
                                return context.createContextualProxy(instance, I1.class);
                            }
                        }
                        """));
        // No override hides the clash: the build succeeds with a warning, no proxy for the list.
        assertTrue(result.success(), diagnostics(result));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(null).contains("conflicting methods") && d.getMessage(null).contains("fallback")),
                diagnostics(result));

        try (URLClassLoader loader = loader(result)) {
            ContextualProxyProvider provider = provider(loader, "demo");
            Class<?> i1 = loader.loadClass("demo.I1");
            Class<?> i2 = loader.loadClass("demo.I2");
            Object instance = loader.loadClass("demo.Both").getDeclaredConstructor().newInstance();
            RecordingRunner runner = new RecordingRunner(Map.of());

            assertNull(provider.create(List.of(i1, i2), instance, runner));
            Object proxy = provider.create(List.of(i1), instance, runner);
            assertNotNull(proxy);
            assertEquals("both", i1.getMethod("get").invoke(proxy));
        }
    }
}

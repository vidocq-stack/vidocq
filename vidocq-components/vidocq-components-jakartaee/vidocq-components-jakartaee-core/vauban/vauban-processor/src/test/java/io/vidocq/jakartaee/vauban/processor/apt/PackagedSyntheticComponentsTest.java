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
package io.vidocq.jakartaee.vauban.processor.apt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.api.ExtensionPhase;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.jakartaee.vauban.processor.VaubanProcessor;
import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.build.compatible.spi.Types;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The synthetic beans and observers of a packaged application: the processor runs the build compatible extensions while
 * the application compiles and writes what they registered in the archive, the freeze runs them again on the whole
 * deployment, and the start reads both. The extensions here work on the interfaces annotated {@link Remote}, which the
 * application compiles and which are no beans: no list of bean classes names them.
 */
@DisplayName("The synthetic components of a packaged application")
class PackagedSyntheticComponentsTest {

    private static final String SCOPE_KEY = "packaged.synthetic.scope";
    private static final String NORMAL_SCOPE = "normal";
    private static final String FACADE = "app.Shop";

    private static final String REMOTE_CLIENT = """
            package app;
            import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
            @Remote
            public interface Client {
                String call();
                default String twice() {
                    return call() + call();
                }
            }
            """;

    /** Two injected clients, read by the test through the JDK types the application and the test share. */
    private static final String SHOP = """
            package app;
            import jakarta.inject.Inject;
            @jakarta.enterprise.context.Dependent
            public class Shop implements java.util.function.Supplier<Object[]> {
                @Inject Client first;
                @Inject Client second;
                @Override
                public Object[] get() {
                    return new Object[] {first, second, first.call(), first.twice()};
                }
            }
            """;

    /** Its transaction is always in progress; the test completes it through the JDK type, committed or not. */
    private static final String TRANSACTION_PROVIDER = """
            package app;
            import io.vidocq.jakartaee.vauban.api.TransactionNotifier;
            import java.util.ArrayList;
            import java.util.List;
            @jakarta.inject.Singleton
            public class Till implements TransactionNotifier, java.util.function.Consumer<Boolean> {
                private final List<Listener> listeners = new ArrayList<>();
                @Override
                public Registration register(Listener listener) {
                    listeners.add(listener);
                    return Registration.REGISTERED;
                }
                @Override
                public void accept(Boolean committed) {
                    listeners.forEach(listener -> listener.afterCompletion(committed));
                    listeners.clear();
                }
            }
            """;

    @TempDir
    Path directory;

    /** Registers, for each {@link Remote} interface, a bean that implements it, in the scope {@link #scope} gives. */
    public abstract static class RemoteExtension implements BuildCompatibleExtension {
        final Map<String, ClassInfo> found = new LinkedHashMap<>();
        Class<? extends Annotation> scope = Dependent.class;

        void found(ClassInfo type) {
            found.put(type.name(), type);
        }

        void register(SyntheticComponents components, Types types) {
            found.forEach((name, type) -> components.addBean(Object.class).type(types.ofClass(type)).scope(scope)
                    .withParam(RemoteCreator.TYPE, name).createWith(RemoteCreator.class));
        }
    }

    /** The scope is the same at build and at start. */
    public static class ApplicationScopedExtension extends RemoteExtension {
        @Enhancement(types = Object.class, withAnnotations = Remote.class)
        public void find(ClassConfig type) {
            found(type.info());
            scope = ApplicationScoped.class;
        }

        @Synthesis
        public void synthesize(SyntheticComponents components, Types types) {
            register(components, types);
        }
    }

    /** Its trigger is a member annotation type. */
    public static class NestedTriggerExtension extends RemoteExtension {
        @Enhancement(types = Object.class, withAnnotations = Remote.Nested.class)
        public void find(ClassConfig type) {
            found(type.info());
        }

        @Synthesis
        public void synthesize(SyntheticComponents components, Types types) {
            register(components, types);
        }
    }

    /** Registers the classes annotated {@link Remote}, each created by its constructor. */
    public static class ApplicationScopedClassExtension extends RemoteExtension {
        @Enhancement(types = Object.class, withAnnotations = Remote.class)
        public void find(ClassConfig type) {
            found(type.info());
        }

        @Synthesis
        public void synthesize(SyntheticComponents components, Types types) {
            found.forEach((name, type) -> components.addBean(Object.class).type(types.ofClass(type))
                    .scope(ApplicationScoped.class).withParam(RemoteCreator.TYPE, name)
                    .createWith(ConstructorCreator.class));
        }
    }

    /** Creates an instance of the class {@link RemoteCreator#TYPE} names. */
    public static class ConstructorCreator implements SyntheticBeanCreator<Object> {
        @Override
        public Object create(Instance<Object> lookup, Parameters params) {
            try {
                return Class.forName(params.get(RemoteCreator.TYPE, String.class), true,
                        Thread.currentThread().getContextClassLoader()).getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** The scope is a configuration value, read where the application starts. */
    public static class ConfiguredScopeExtension extends RemoteExtension {
        @Enhancement(types = Object.class, withAnnotations = Remote.class)
        public void find(ClassConfig type) {
            found(type.info());
            if (!ExtensionPhase.isBuildTime() && NORMAL_SCOPE.equals(System.getProperty(SCOPE_KEY))) {
                scope = ApplicationScoped.class;
            }
        }

        @Synthesis
        public void synthesize(SyntheticComponents components, Types types) {
            register(components, types);
            components.addObserver(Startup.class).withParam(StartRecorder.NAMES,
                    found.keySet().toArray(String[]::new)).observeWith(StartRecorder.class);
        }
    }

    /** Implements the interface named by {@link #TYPE}, which the class loader of the deployment defines. */
    public static class RemoteCreator implements SyntheticBeanCreator<Object> {
        static final String TYPE = "type";

        @Override
        public Object create(Instance<Object> lookup, Parameters params) {
            var loader = Thread.currentThread().getContextClassLoader();
            try {
                return Proxy.newProxyInstance(loader,
                        new Class<?>[] {Class.forName(params.get(TYPE, String.class), false, loader)},
                        (instance, method, arguments) -> method.getName().equals("call") ? "called" : "twice called");
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Registers observers of the start: one that checks what it collected, and two that differ by a parameter only. */
    public static class StartCheckExtension implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            for (var names : List.of(new String[] {"a", "b"}, new String[] {"c"}, new String[] {"c"})) {
                components.addObserver(Startup.class).withParam(StartRecorder.NAMES, names)
                        .observeWith(StartRecorder.class);
            }
        }
    }

    /** Records the parameter of each notification. */
    public static class StartRecorder implements SyntheticObserver<Startup> {
        static final String NAMES = "names";
        static final List<String> NOTIFIED = new CopyOnWriteArrayList<>();

        static List<String> notified() {
            return List.copyOf(NOTIFIED);
        }

        @Override
        public void observe(EventContext<Startup> event, Parameters params) {
            NOTIFIED.add(Arrays.toString(params.get(NAMES, String[].class)));
        }
    }

    /** Registers an observer of the text events, notified once their transaction committed. */
    public static class AfterSuccessExtension implements BuildCompatibleExtension {
        @Synthesis
        public void synthesize(SyntheticComponents components) {
            components.addObserver(String.class).transactionPhase(TransactionPhase.AFTER_SUCCESS)
                    .observeWith(TextRecorder.class);
        }
    }

    /** Records the text events. */
    public static class TextRecorder implements SyntheticObserver<String> {
        static final List<String> NOTIFIED = new CopyOnWriteArrayList<>();

        static List<String> notified() {
            return List.copyOf(NOTIFIED);
        }

        @Override
        public void observe(EventContext<String> event, Parameters params) {
            NOTIFIED.add(event.getEvent());
        }
    }

    @BeforeEach
    @AfterEach
    void forget() {
        StartRecorder.NOTIFIED.clear();
        TextRecorder.NOTIFIED.clear();
        System.clearProperty(SCOPE_KEY);
    }

    /** Compiles the application with {@code extension} on the processor path and gives its output directory. */
    private Path compiled(Class<?> extension, Map<String, String> sources) throws IOException {
        var processor = new VaubanProcessor();
        processor.overrideBceClasses(List.of(extension));
        var result = ProcessorCompiler.compile(directory, sources, List.of(), processor);
        assertTrue(result.success(), () -> "the application must compile: " + result.messages());
        return result.classes();
    }

    /** A bean of a library no processor saw, as a deployment has: without one, every extension ran at compile. */
    @Dependent
    public static class LibraryBean {
    }

    /** The deployment of the application {@code loader} reads, with a library and {@code extensions} on its path. */
    private static VaubanContainerBuilder deployment(ClassLoader loader, Class<?>... extensions) {
        var builder = VaubanContainer.builder().classLoader(loader).scanClasspath().addBeanClass(LibraryBean.class);
        for (var extension : extensions) {
            builder.addBeanClass(extension);
        }
        return builder;
    }

    /** Freezes {@code extension} on the application compiled in {@code output}, as its build does. */
    private void freeze(Path output, Class<?> extension) throws IOException {
        try (var loader = applicationLoader(output)) {
            var outcome = deployment(loader, extension).freezeExtensions(output);
            assertTrue(outcome.frozen(), outcome.reason());
        }
    }

    private URLClassLoader applicationLoader(Path output) throws IOException {
        return new URLClassLoader(new URL[] {output.toUri().toURL()}, getClass().getClassLoader());
    }

    /** Starts the application compiled in {@code output} and hands {@code use} its container. */
    private void start(Path output, Consumer<VaubanContainer> use, Class<?>... extensions) throws IOException {
        var caller = Thread.currentThread().getContextClassLoader();
        try (var loader = applicationLoader(output)) {
            Thread.currentThread().setContextClassLoader(loader);
            try (var container = deployment(loader, extensions).build()) {
                use.accept(container);
            }
        } finally {
            Thread.currentThread().setContextClassLoader(caller);
        }
    }

    /** What the {@code Shop} of the application gives: its two clients, then what the first one answers. */
    private static Object[] shop(VaubanContainer container) {
        return (Object[]) ((Supplier<?>) container.select(load(container, FACADE))).get();
    }

    private static Class<?> load(VaubanContainer container, String name) {
        try {
            return container.classLoader().loadClass(name);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertAnswers(Object[] shop) {
        assertEquals(List.of("called", "twice called"), List.of(shop[2], shop[3]));
    }

    // ---- BUG-20261205-71: the client proxy of a bean registered by its types alone ----

    @Test
    @DisplayName("a bean of a normal scope registered as an Object typed by an interface the application compiles is"
            + " called through the proxy the processor wrote (BUG-20261205-71)")
    void aBeanTypedByACompiledInterfaceHasItsProxyWrittenAtBuild() throws IOException {
        var output = compiled(ApplicationScopedExtension.class, Map.of("app/Client.java", REMOTE_CLIENT,
                "app/Shop.java", SHOP));
        freeze(output, ApplicationScopedExtension.class);

        start(output, container -> {
            var shop = shop(container);
            assertAnswers(shop);
            assertFalse(Proxy.isProxyClass(shop[0].getClass()), () -> "built at start: " + shop[0].getClass());
            assertSame(shop[0], shop[1]);
        }, ApplicationScopedExtension.class);
    }

    @Test
    @DisplayName("the proxy is written next to the interface, once, whatever the interface inherits; none for a private one"
            + " (BUG-20261205-71)")
    void theProxyLivesNextToTheInterface() throws IOException {
        var output = compiled(ApplicationScopedExtension.class, Map.of("lib/Hidden.java", """
                package lib;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                @Remote
                interface Hidden extends java.util.concurrent.Callable<String>, java.util.Comparator<Integer> {
                }
                """, "lib/Generic.java", """
                package lib;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                @Remote
                public interface Generic<T extends Number> extends java.util.function.Function<java.util.List<T>, T> {
                }
                """, "lib/Outer.java", """
                package lib;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                public class Outer {
                    @Remote
                    private interface Secret {
                    }
                    @Remote
                    public interface Nested {
                        Nested self();
                    }
                }
                """, "app/Other.java", """
                package app;
                @jakarta.inject.Qualifier
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Other {
                }
                """, "app/Client.java", REMOTE_CLIENT, "app/Shop.java", SHOP.replace("@Inject Client second;", """
                @Inject Client second;
                    @jakarta.enterprise.inject.Produces @jakarta.enterprise.context.ApplicationScoped
                    @Other
                    static Client other() {
                        return null;
                    }
                """)));

        try (var files = Files.walk(output)) {
            assertEquals(List.of("app/Client", "lib/Generic", "lib/Hidden", "lib/Outer_Nested"),
                    files.map(file -> output.relativize(file).toString().replace('\\', '/'))
                            .filter(file -> file.endsWith("_ClientProxy.class"))
                            .map(file -> file.substring(0, file.indexOf("$$"))).sorted().toList());
        }
        start(output, container -> assertAnswers(shop(container)), ApplicationScopedExtension.class);
    }

    @Test
    @DisplayName("a class of the application registered by its type has its client proxy written at build, and a class the"
            + " compilation does not see none (BUG-20261205-71)")
    void aBeanTypedByACompiledClassHasItsProxyWrittenAtBuild() throws IOException {
        var output = compiled(ApplicationScopedClassExtension.class, Map.of("lib/Gauge.java", """
                package lib;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                @Remote
                public class Gauge implements java.util.function.IntSupplier {
                    @Override
                    public int getAsInt() {
                        return 7;
                    }
                }
                """, "lib/Locked.java", """
                package lib;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                @Remote
                public final class Locked {
                }
                """));

        assertTrue(Files.isRegularFile(output.resolve("lib/Gauge_ClientProxy.class")));
        assertFalse(Files.exists(output.resolve("lib/Locked_ClientProxy.class")), "a final class has no proxy");
        start(output, container -> {
            var gauge = (java.util.function.IntSupplier) container.select(load(container, "lib.Gauge"));
            assertEquals("lib.Gauge_ClientProxy", gauge.getClass().getName());
            assertEquals(7, gauge.getAsInt());
        });
    }

    // ---- BUG-20261205-72: an extension that leaves work for the start, on classes that are no beans ----

    @Test
    @DisplayName("an extension that asks in @Enhancement runs again at start on the interfaces it saw at build"
            + " (BUG-20261205-72)")
    void anExtensionThatAskedSeesItsInterfacesAgainAtStart() throws IOException {
        var output = compiled(ConfiguredScopeExtension.class, Map.of("app/Client.java", REMOTE_CLIENT,
                "app/Shop.java", SHOP));
        freeze(output, ConfiguredScopeExtension.class);

        start(output, container -> {
            assertTrue(container.extensionsAtStart().frozen(), container.extensionsAtStart().note());
            assertEquals(List.of(ConfiguredScopeExtension.class.getName()), container.extensionsAtStart().ranAtStart());
            var shop = shop(container);
            assertAnswers(shop);
            assertNotSame(shop[0], shop[1], "@Dependent without a key");
        }, ConfiguredScopeExtension.class);
        assertEquals(List.of("[app.Client]"), StartRecorder.notified(), "the observer of the start, and it alone");

        System.setProperty(SCOPE_KEY, NORMAL_SCOPE);
        start(output, container -> {
            var shop = shop(container);
            assertAnswers(shop);
            assertSame(shop[0], shop[1], "the key set at start gives the scope");
        }, ConfiguredScopeExtension.class);
    }

    @Test
    @DisplayName("without a freeze, the start runs the extension on them too (BUG-20261205-72)")
    void withoutAFreezeTheStartHandsTheExtensionItsInterfaces() throws IOException {
        var output = compiled(ConfiguredScopeExtension.class, Map.of("app/Client.java", REMOTE_CLIENT,
                "app/Shop.java", SHOP));
        System.setProperty(SCOPE_KEY, NORMAL_SCOPE);

        start(output, container -> {
            assertNull(container.extensionsAtStart().note());
            var shop = shop(container);
            assertAnswers(shop);
            assertSame(shop[0], shop[1]);
        }, ConfiguredScopeExtension.class);
        assertEquals(List.of("[app.Client]"), StartRecorder.notified());
    }

    @Test
    @DisplayName("an application started without the extension keeps the beans the processor recorded"
            + " (BUG-20261205-72)")
    void withoutTheExtensionTheStartKeepsWhatTheProcessorRecorded() throws IOException {
        var output = compiled(ConfiguredScopeExtension.class, Map.of("app/Client.java", REMOTE_CLIENT,
                "app/Shop.java", SHOP));

        start(output, container -> assertAnswers(shop(container)));
        assertEquals(List.of("[app.Client]"), StartRecorder.notified());
    }

    // ---- BUG-20261205-77: a trigger that is a member annotation type ----

    @Test
    @DisplayName("an extension sees at compile the types that carry its member annotation type, on the type or on a method"
            + " (BUG-20261205-77)")
    void aMemberAnnotationTypeTriggersAnExtension() throws IOException {
        var output = compiled(NestedTriggerExtension.class, Map.of("app/Client.java",
                REMOTE_CLIENT.replace("@Remote", "@Remote.Nested"), "app/Marked.java", """
                package app;
                import io.vidocq.jakartaee.vauban.processor.apt.testfixtures.Remote;
                public interface Marked {
                    @Remote.Nested
                    String call();
                }
                """, "app/Shop.java", SHOP.replace("@Inject Client second;", "@Inject Client second; @Inject Marked m;")));

        start(output, container -> assertAnswers(shop(container)), NestedTriggerExtension.class);
    }

    // ---- BUG-20261205-73: the same observer in the archive and in the record ----

    @Test
    @DisplayName("an observer recorded by the processor and by the freeze is notified once; those an extension registers"
            + " on purpose all stay (BUG-20261205-73)")
    void anObserverRecordedTwiceIsNotifiedOnce() throws IOException {
        var output = compiled(StartCheckExtension.class, Map.of("app/Client.java", REMOTE_CLIENT, "app/Till.java", """
                package app;
                @jakarta.enterprise.context.ApplicationScoped
                public class Till {
                }
                """));
        var once = List.of("[a, b]", "[c]", "[c]");

        start(output, container -> assertEquals(once, sorted(), "extensions run at start"), StartCheckExtension.class);
        StartRecorder.NOTIFIED.clear();
        freeze(output, StartCheckExtension.class);
        start(output, container -> {
            assertTrue(container.extensionsAtStart().ranAtStart().isEmpty());
            assertEquals(once, sorted(), "extensions frozen");
        }, StartCheckExtension.class);
    }

    // ---- Vidocq/vidocq#1239: the transaction phase of a synthetic observer ----

    @Test
    @DisplayName("a synthetic observer is notified in its transaction phase, its extension run at start or frozen"
            + " (Vidocq/vidocq#1239)")
    void aSyntheticObserverKeepsItsTransactionPhase() throws IOException {
        var output = compiled(AfterSuccessExtension.class, Map.of("app/Till.java", TRANSACTION_PROVIDER));

        start(output, PackagedSyntheticComponentsTest::assertNotifiedAfterTheCommitOnly,
                AfterSuccessExtension.class);
        freeze(output, AfterSuccessExtension.class);
        start(output, container -> {
            assertTrue(container.extensionsAtStart().ranAtStart().isEmpty());
            assertNotifiedAfterTheCommitOnly(container);
        }, AfterSuccessExtension.class);
    }

    private static void assertNotifiedAfterTheCommitOnly(VaubanContainer container) {
        TextRecorder.NOTIFIED.clear();
        @SuppressWarnings("unchecked")
        var completion = (Consumer<Boolean>) container.select(load(container, "app.Till"));
        var events = container.getBeanManager().getEvent().select(String.class);

        events.fire("rolled back");
        completion.accept(false);
        events.fire("committed");
        assertEquals(List.of(), TextRecorder.notified(), "nothing before the transaction completes");
        completion.accept(true);

        assertEquals(List.of("committed"), TextRecorder.notified());
    }

    private static List<String> sorted() {
        var notified = new ArrayList<>(StartRecorder.NOTIFIED);
        notified.sort(null);
        return notified;
    }
}

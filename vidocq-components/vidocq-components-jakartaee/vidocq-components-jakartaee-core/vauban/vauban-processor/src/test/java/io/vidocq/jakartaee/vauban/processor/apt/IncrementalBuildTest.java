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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.processor.VaubanProcessor;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import javax.annotation.processing.AbstractProcessor;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BUG-20261222-40: an incremental build compiles the changed files only, and reads the others from the output
 * folder. Eclipse's builder (JDT APT, also behind VS Code's Java extension) does it on every save: the processor saw
 * the changed bean alone and wrote a {@code vauban-beans.list}, a {@code _VaubanComponents} and a weave plan of that
 * bean alone, so the other beans of the module vanished until a clean build. Here javac compiles the changed file
 * into the previous output, with that output on the class path, as the IDE does.
 */
@DisplayName("BUG-20261222-40: an incremental build keeps the beans of the files it did not recompile")
class IncrementalBuildTest {

    private static final String BEANS = "META-INF/vauban-beans.list";
    private static final String PLAN = "META-INF/vauban/weave-plan";
    private static final String RECORD = "META-INF/vauban/indexed-types.list";
    private static final String PROVIDER = "com/acme/inc/_VaubanComponents.java";
    private static final String TEST_PROVIDER = "com/acme/inc/_VaubanComponentsTests.java";

    private static final String FANCY = """
            package com.acme.inc;
            @jakarta.inject.Qualifier
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE, java.lang.annotation.ElementType.FIELD})
            public @interface Fancy {}
            """;

    private static final String GREETER = """
            package com.acme.inc;
            @jakarta.enterprise.context.ApplicationScoped
            public class Greeter {
                public String greet() { return "hello"; }
            }
            """;

    private static final String GREETER_CHANGED = GREETER.replace("\"hello\"", "\"bonjour\"");

    private static final String HELLO = """
            package com.acme.inc;
            @jakarta.enterprise.context.ApplicationScoped
            public class Hello {
                @jakarta.inject.Inject Greeter greeter;
                @jakarta.inject.Inject @Fancy Clock clock;
            }
            """;

    private static final String CLOCK = """
            package com.acme.inc;
            @Fancy
            @jakarta.enterprise.context.Dependent
            public class Clock {}
            """;

    private static final String SPARE = """
            package com.acme.inc;
            @jakarta.enterprise.context.ApplicationScoped
            public class Spare {}
            """;

    private static final String SPARE_PLAIN = """
            package com.acme.inc;
            public class Spare {}
            """;

    private static final String SERVICE = """
            package com.acme.inc;
            @jakarta.enterprise.inject.Stereotype
            @jakarta.enterprise.context.ApplicationScoped
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
            public @interface Service {}
            """;

    private static final String BILLING = """
            package com.acme.inc;
            @Service
            public class Billing {}
            """;

    private static final String LEDGER = """
            package com.acme.inc;
            public interface Ledger {
                String total();
            }
            """;

    private static final String LEDGER_EXTENSION = """
            package com.acme.inc;
            @io.vidocq.jakartaee.vauban.api.ClientProxies(Ledger.class)
            public class LedgerExtension {}
            """;

    private static final String CLOCKS = """
            package com.acme.inc;
            public class Clocks {
                @jakarta.enterprise.inject.Produces
                static java.time.Clock clock() { return java.time.Clock.systemUTC(); }
            }
            """;

    @TempDir
    Path tmp;

    @Test
    @DisplayName("recompiling one bean keeps every bean in the beans list, the provider and the weave plan")
    void oneChangedBeanKeepsTheOthers() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), module());
        var full = Snapshot.of(out, PROVIDER);
        assertTrue(full.beans().contains("com.acme.inc.Hello") && full.provider().contains("Fancy_Literal")
                && full.classes().contains("Hello_ClientProxy.class"), () -> "the fixture is no deployment: " + full);

        var messages = compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(),
                Map.of("Greeter.java", GREETER_CHANGED));

        var incremental = Snapshot.of(out, PROVIDER);
        assertEquals(List.of(), messages.stream().filter(m -> !m.startsWith("NOTE")).toList(),
                "reading the other types again costs no warning");
        assertEquals(full.beans(), incremental.beans(), "the beans of the files not recompiled must stay listed");
        assertEquals(full.provider(), incremental.provider(), "the provider must still create every bean");
        assertEquals(full.plan(), incremental.plan(), "the weave plan must still cover every bean");
        assertEquals(full.classes(), incremental.classes(),
                "the proxies of the beans not recompiled are generated and woven again, byte for byte");
    }

    @Test
    @DisplayName("an incremental build under Eclipse's view of the output folder keeps the other beans too")
    void eclipseIncrementalBuildKeepsTheOthers() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), EclipseLikeProcessor::new, module());
        var full = Snapshot.of(out, PROVIDER);

        compile("incremental", out, List.of(out.classes()), EclipseLikeProcessor::new, Map.of("Greeter.java",
                GREETER_CHANGED));

        var incremental = Snapshot.of(out, PROVIDER);
        assertEquals(full.beans(), incremental.beans());
        assertEquals(full.provider(), incremental.provider(),
                "the qualifier declared in the module is covered by its provider, recompiled or not");
    }

    @Test
    @DisplayName("a bean whose class left the output leaves the beans list and the provider")
    void aDeletedBeanLeaves() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), module());
        assertTrue(Files.readString(out.classes().resolve(BEANS)).contains("com.acme.inc.Spare"));
        // What the IDE does when Spare.java is deleted: its class files and generated sources go.
        for (var file : List.of(out.classes().resolve("com/acme/inc/Spare.class"),
                out.classes().resolve("com/acme/inc/Spare_ClientProxy.class"),
                out.generated().resolve("com/acme/inc/Spare_ClientProxy.java"))) {
            Files.deleteIfExists(file);
        }

        compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(), Map.of("Greeter.java",
                GREETER_CHANGED));

        var incremental = Snapshot.of(out, PROVIDER);
        assertFalse(incremental.beans().contains("com.acme.inc.Spare"), incremental.beans());
        assertFalse(incremental.provider().contains("Spare"), incremental.provider());
        assertTrue(incremental.beans().contains("com.acme.inc.Hello"), incremental.beans());
    }

    @Test
    @DisplayName("a recompiled class that lost its bean defining annotation leaves the beans list")
    void aBeanThatLostItsAnnotationLeaves() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), module());

        compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(), Map.of("Spare.java",
                SPARE_PLAIN, "Greeter.java", GREETER_CHANGED));

        var incremental = Snapshot.of(out, PROVIDER);
        assertFalse(incremental.beans().contains("com.acme.inc.Spare"), incremental.beans());
        assertTrue(incremental.beans().contains("com.acme.inc.Hello"), incremental.beans());
    }

    @Test
    @DisplayName("recompiling one test class keeps the other test beans, and adopts no main bean")
    void oneChangedTestClassKeepsTheOtherTestBeans() throws IOException {
        var main = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("main", main, List.of(), UnaryOperator.identity(), module());
        var test = new Output(tmp.resolve("test-classes"), tmp.resolve("generated-test"));
        compile("test", test, List.of(main.classes()), UnaryOperator.identity(), Map.of(
                "FirstTest.java", testBean("FirstTest", "a"), "SecondTest.java", testBean("SecondTest", "b")));
        var full = Snapshot.of(test, TEST_PROVIDER);

        compile("test-incremental", test, List.of(test.classes(), main.classes()), UnaryOperator.identity(),
                Map.of("FirstTest.java", testBean("FirstTest", "c")));

        var incremental = Snapshot.of(test, TEST_PROVIDER);
        assertEquals(full.beans(), incremental.beans(), "the test list keeps SecondTest and the main beans");
        assertEquals(full.provider(), incremental.provider(), "the test provider creates the test beans alone");
        assertFalse(Files.exists(test.classes().resolve("com/acme/inc/_VaubanComponents.class")));
    }

    @Test
    @DisplayName("a full build writes the same aggregates, in the same order, fresh or over its previous output")
    void aFullBuildIsUnchanged() throws IOException {
        var fresh = new Output(tmp.resolve("fresh-classes"), tmp.resolve("fresh-generated"));
        compile("fresh", fresh, List.of(), UnaryOperator.identity(), module());
        var again = new Output(tmp.resolve("again-classes"), tmp.resolve("again-generated"));
        compile("again", again, List.of(), UnaryOperator.identity(), module());
        assertEquals(Snapshot.of(fresh, PROVIDER), Snapshot.of(again, PROVIDER));
        assertEquals(Files.readString(fresh.classes().resolve(RECORD)), Files.readString(again.classes().resolve(RECORD)));

        compile("rebuild", again, List.of(again.classes()), UnaryOperator.identity(), module());

        assertEquals(Snapshot.of(fresh, PROVIDER), Snapshot.of(again, PROVIDER),
                "a full build over its previous output reads its sources, not the previous record");
        assertEquals(List.of("com.acme.inc.Clock", "com.acme.inc.Greeter", "com.acme.inc.Hello", "com.acme.inc.Spare"),
                Files.readString(again.classes().resolve(RECORD)).lines().filter(l -> !l.startsWith("#")).toList());
    }

    @Test
    @DisplayName("when the last bean lost its annotation, an empty beans list replaces the previous one")
    void theLastBeanThatLostItsAnnotationLeavesAnEmptyList() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), Map.of("Spare.java", SPARE));

        compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(), Map.of("Spare.java",
                SPARE_PLAIN));

        assertEquals(List.of(), names(out.classes().resolve(BEANS)), "Spare is no bean any more");
        assertEquals(List.of(), names(out.classes().resolve(RECORD)));
    }

    @Test
    @DisplayName("a bean not recompiled leaves when its stereotype, recompiled, is no stereotype any more")
    void aBeanWhoseStereotypeWentLeaves() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), Map.of("Service.java", SERVICE,
                "Billing.java", BILLING, "Greeter.java", GREETER));
        assertTrue(names(out.classes().resolve(BEANS)).contains("com.acme.inc.Billing"));

        compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(), Map.of("Service.java",
                SERVICE.replace("@jakarta.enterprise.inject.Stereotype", ""), "Greeter.java", GREETER_CHANGED));

        assertEquals(List.of("com.acme.inc.Greeter"), names(out.classes().resolve(BEANS)));
    }

    @Test
    @DisplayName("a class listing @ClientProxies and a class indexed by a member only are read again too")
    void declaredProxiesAndMemberTriggersAreReadAgain() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), Map.of("Greeter.java", GREETER,
                "Ledger.java", LEDGER, "LedgerExtension.java", LEDGER_EXTENSION, "Clocks.java", CLOCKS));
        var full = Snapshot.of(out, PROVIDER);
        var indexed = Files.readString(out.classes().resolve(RECORD));
        assertTrue(full.provider().contains("com.acme.inc.Ledger") && indexed.contains("com.acme.inc.Clocks"),
                () -> full.provider() + indexed);

        compile("incremental", out, List.of(out.classes()), UnaryOperator.identity(), Map.of("Greeter.java",
                GREETER_CHANGED));

        assertEquals(full.provider(), Snapshot.of(out, PROVIDER).provider(), "the Ledger proxy is still created");
        assertEquals(indexed, Files.readString(out.classes().resolve(RECORD)));
    }

    @Test
    @DisplayName("a previous type the compiler cannot see, its output off the class path, is left out")
    void aTypeOffTheClassPathIsLeftOut() throws IOException {
        var out = new Output(tmp.resolve("classes"), tmp.resolve("generated"));
        compile("full", out, List.of(), UnaryOperator.identity(), module());

        compile("incremental", out, List.of(), UnaryOperator.identity(), Map.of("Greeter.java", GREETER_CHANGED));

        assertEquals(List.of("com.acme.inc.Greeter"), names(out.classes().resolve(BEANS)));
    }

    private static List<String> names(Path list) throws IOException {
        return Files.readString(list).lines().filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
    }

    private static Map<String, String> module() {
        var sources = new LinkedHashMap<String, String>();
        sources.put("Fancy.java", FANCY);
        sources.put("Greeter.java", GREETER);
        sources.put("Hello.java", HELLO);
        sources.put("Clock.java", CLOCK);
        sources.put("Spare.java", SPARE);
        return sources;
    }

    private static String testBean(String name, String tag) {
        return """
                package com.acme.inc;
                @jakarta.enterprise.context.ApplicationScoped
                public class %s {
                    @jakarta.inject.Inject Greeter greeter;
                    public String tag() { return "%s"; }
                }
                """.formatted(name, tag);
    }

    /** Where a compilation writes: its class output and its generated sources. */
    private record Output(Path classes, Path generated) {
    }

    /**
     * The aggregates a compilation leaves in its output, and the digest of each class file but the one the
     * incremental builds change ({@code Greeter.class}). javac's weaving runs the weave plan at the end of the task
     * and deletes it; Eclipse's builder runs no javac plugin, and leaves it.
     */
    private record Snapshot(String beans, String provider, String plan, String classes) {

        static Snapshot of(Output out, String provider) throws IOException {
            return new Snapshot(read(out.classes().resolve(BEANS)), read(out.generated().resolve(provider)),
                    read(out.classes().resolve(PLAN)), classDigests(out.classes()));
        }

        private static String classDigests(Path classes) throws IOException {
            try (var files = Files.walk(classes)) {
                var lines = new ArrayList<String>();
                for (var file : files.filter(f -> f.toString().endsWith(".class"))
                        .filter(f -> !f.getFileName().toString().equals("Greeter.class")).sorted().toList()) {
                    lines.add(classes.relativize(file) + " " + Arrays.hashCode(Files.readAllBytes(file)));
                }
                return String.join("\n", lines);
            }
        }

        private static String read(Path file) throws IOException {
            return Files.isRegularFile(file) ? Files.readString(file) : "";
        }
    }

    /**
     * Compiles {@code sources} (file name to content, all in {@code com.acme.inc}) into {@code out}, with
     * {@code classPath} first on the class path, asserts the compilation succeeds and returns its diagnostics.
     */
    private List<String> compile(String name, Output out, List<Path> classPath,
            UnaryOperator<AbstractProcessor> runner, Map<String, String> sources) throws IOException {
        var dir = Files.createDirectories(tmp.resolve(name + "-src/com/acme/inc"));
        var files = new ArrayList<Path>();
        for (var source : sources.entrySet()) {
            files.add(Files.writeString(dir.resolve(source.getKey()), source.getValue()));
        }
        Files.createDirectories(out.classes());
        Files.createDirectories(out.generated());
        var entries = new ArrayList<String>();
        classPath.forEach(entry -> entries.add(entry.toString()));
        entries.add(ProcessorCompiler.classPath());
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = compiler.getTask(null, fileManager, diagnostics, List.of("-d", out.classes().toString(),
                    "-s", out.generated().toString(), "--release", "25", "-proc:full",
                    "-classpath", String.join(File.pathSeparator, entries)), null,
                    fileManager.getJavaFileObjectsFromPaths(files));
            task.setProcessors(List.of(runner.apply(new VaubanProcessor())));
            boolean ok = task.call();
            var messages = diagnostics.getDiagnostics().stream()
                    .map(d -> d.getKind() + ": " + d.getMessage(null)).toList();
            assertTrue(ok, name + " failed: " + messages);
            return messages;
        }
    }
}

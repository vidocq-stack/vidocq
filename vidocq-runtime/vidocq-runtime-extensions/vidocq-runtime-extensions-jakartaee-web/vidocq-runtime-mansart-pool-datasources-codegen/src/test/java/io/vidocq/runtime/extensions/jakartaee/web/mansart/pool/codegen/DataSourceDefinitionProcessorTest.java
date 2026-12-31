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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@code @DataSourceDefinition} becomes at build: a holder per pool, its values and the link of its name. */
class DataSourceDefinitionProcessorTest {

    private static final String DEFINITIONS = ResourceDefinitionFile.path("datasource");
    private static final String LINKS = "META-INF/vidocq/jndi-links.properties";

    private static final String ORDERS = """
            @DataSourceDefinition(name = "java:app/jdbc/orders", className = "org.h2.jdbcx.JdbcDataSource",
                    url = "jdbc:h2:mem:orders", user = "sa", password = "s3cret", maxPoolSize = 4,
                    properties = {"MODE=PostgreSQL"})
            """;

    @TempDir
    private Path root;

    /** What a compilation gave. */
    private record Compiled(boolean ok, List<Diagnostic<?>> diagnostics, Path classes, Path generated) {

        Map<String, String> resource(String name) throws IOException {
            Properties read = new Properties();
            read.load(new StringReader(Files.readString(classes.resolve(name))));
            Map<String, String> values = new TreeMap<>();
            read.stringPropertyNames().forEach(key -> values.put(key, read.getProperty(key)));
            return values;
        }

        List<ResourceDefinition> definitions() throws IOException {
            try (InputStream in = Files.newInputStream(classes.resolve(DEFINITIONS))) {
                return ResourceDefinitionFile.read(in);
            }
        }

        List<String> holders() throws IOException {
            try (var files = Files.walk(generated)) {
                return files.filter(Files::isRegularFile).map(file -> file.getFileName().toString()).sorted().toList();
            }
        }

        String holder(String fileName) throws IOException {
            return Files.readString(generated.resolve("app").resolve(fileName));
        }

        List<String> messages(Diagnostic.Kind kind) {
            return diagnostics.stream().filter(d -> d.getKind() == kind).map(d -> d.getMessage(null)).toList();
        }
    }

    private Compiled compile(String directory, String annotations) throws IOException {
        return compile(directory, annotations, "");
    }

    private Compiled compile(String directory, String annotations, String configuration) throws IOException {
        Path classes = Files.createDirectories(root.resolve(directory).resolve("classes"));
        Path generated = Files.createDirectories(root.resolve(directory).resolve("generated"));
        Path source = root.resolve(directory).resolve("App.java");
        Files.writeString(source, """
                package app;
                import jakarta.annotation.sql.DataSourceDefinition;
                import jakarta.annotation.sql.DataSourceDefinitions;
                %s
                public class App {}
                """.formatted(annotations));
        if (!configuration.isEmpty()) {
            Files.writeString(classes.resolve("vidocq.properties"), configuration);
        }
        String path = System.getProperty("java.class.path");
        List<String> options = List.of("-classpath", path, "-processorpath", path,
                "-processor", VidocqDataSourcesProcessor.class.getName(),
                "-d", classes.toString(), "-s", generated.toString());
        List<Diagnostic<?>> diagnostics = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            boolean ok = compiler.getTask(null, files, diagnostics::add, options, null,
                    files.getJavaFileObjects(source)).call();
            return new Compiled(ok, diagnostics, classes, generated);
        }
    }

    @Test
    void aDefinitionGivesAHolderAndItsValues() throws IOException {
        Compiled compiled = compile("one", ORDERS);

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        String holder = compiled.holder("_jdbc_orders$DataSource.java");
        assertTrue(holder.contains("@Named(\"jdbc/orders\")"), holder);
        assertTrue(holder.contains("pool.ManagedDataSource"), holder);
        assertEquals(List.of(new ResourceDefinition("datasource", "java:app/jdbc/orders", "@DataSourceDefinition",
                Map.of("url", "jdbc:h2:mem:orders", "user", "sa", "password", "s3cret", "maxPoolSize", "4"),
                Map.of("MODE", "PostgreSQL"))),
                compiled.definitions());
        assertEquals(Map.of("java:app/jdbc/orders", "java:comp/env/jdbc/orders"), compiled.resource(LINKS));
        assertEquals(List.of("jdbc/orders"),
                Files.readAllLines(compiled.classes().resolve("META-INF/vidocq/datasources.list")));
    }

    @Test
    void aRelativeNameIsUnderCompEnvAndHasNoLink() throws IOException {
        Compiled compiled = compile("relative",
                "@DataSourceDefinition(name = \"jdbc/orders\", className = \"x.Y\", url = \"jdbc:h2:mem:o\")");

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        assertEquals(List.of(new ResourceDefinition("datasource", "java:comp/env/jdbc/orders",
                        "@DataSourceDefinition", Map.of("url", "jdbc:h2:mem:o"), Map.of())),
                compiled.definitions());
        assertFalse(Files.exists(compiled.classes().resolve(LINKS)));
    }

    @Test
    void severalDefinitionsOfOneClass() throws IOException {
        String first = "@DataSourceDefinition(name = \"java:global/b\", className = \"x.Y\", url = \"jdbc:h2:mem:b\")";
        String second = "@DataSourceDefinition(name = \"java:app/a\", className = \"x.Y\", url = \"jdbc:h2:mem:a\")";

        for (String annotations : List.of(first + "\n" + second,
                "@DataSourceDefinitions({" + first + ", " + second + "})")) {
            Compiled compiled = compile("several" + annotations.length(), annotations);

            assertTrue(compiled.ok(), compiled.diagnostics().toString());
            assertEquals(List.of("_a$DataSource.java", "_b$DataSource.java"), compiled.holders());
            assertEquals(List.of(
                    new ResourceDefinition("datasource", "java:app/a", "@DataSourceDefinition",
                            Map.of("url", "jdbc:h2:mem:a"), Map.of()),
                    new ResourceDefinition("datasource", "java:global/b", "@DataSourceDefinition",
                            Map.of("url", "jdbc:h2:mem:b"), Map.of())),
                    compiled.definitions());
        }
    }

    @Test
    void twoNamesOfOnePoolFailTheCompilation() throws IOException {
        Compiled compiled = compile("clash", """
                @DataSourceDefinition(name = "java:app/jdbc/x", className = "x.Y", url = "jdbc:h2:mem:1", password = "s3cret")
                @DataSourceDefinition(name = "java:comp/env/jdbc/x", className = "x.Y", url = "jdbc:h2:mem:2")
                """);

        assertFalse(compiled.ok());
        String error = compiled.messages(Diagnostic.Kind.ERROR).getFirst();
        assertTrue(error.contains("java:app/jdbc/x") && error.contains("java:comp/env/jdbc/x"), error);
        assertFalse(compiled.diagnostics().toString().contains("s3cret"), compiled.diagnostics().toString());
    }

    @Test
    void aNameWithoutAPoolFailsTheCompilation() throws IOException {
        for (String name : List.of("", "java:app/", "java:jdbc/orders")) {
            Compiled compiled = compile("bad" + name.length(),
                    "@DataSourceDefinition(name = \"" + name + "\", className = \"x.Y\", url = \"jdbc:h2:mem:o\")");

            assertFalse(compiled.ok(), name);
            assertTrue(compiled.messages(Diagnostic.Kind.ERROR).getFirst().contains("java:app/jdbc/orders"),
                    compiled.diagnostics().toString());
        }
    }

    @Test
    void twoPoolsWhoseHoldersWouldHaveOneClassNameEachGetTheirs() throws IOException {
        Compiled compiled = compile("sanitized", """
                @DataSourceDefinition(name = "jdbc/orders", className = "x.Y", url = "jdbc:h2:mem:1")
                @DataSourceDefinition(name = "jdbc_orders", className = "x.Y", url = "jdbc:h2:mem:2")
                """);

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        assertEquals(2, compiled.holders().size(), compiled.holders().toString());
    }

    @Test
    void theSettingsNothingAppliesAreOneWarning() throws IOException {
        Compiled compiled = compile("ignored", """
                @DataSourceDefinition(name = "jdbc/orders", className = "x.Y", url = "jdbc:h2:mem:o",
                        isolationLevel = 2, transactional = false, initialPoolSize = 1, maxStatements = 5,
                        loginTimeout = 3, serverName = "db", portNumber = 5432, databaseName = "orders")
                """);

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        List<String> warnings = compiled.messages(Diagnostic.Kind.WARNING).stream()
                .filter(message -> message.contains("jdbc/orders")).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        for (String setting : List.of("isolationLevel", "transactional", "initialPoolSize", "maxStatements",
                "loginTimeout", "serverName", "portNumber", "databaseName")) {
            assertTrue(warnings.getFirst().contains(setting), warnings.getFirst());
        }
    }

    @Test
    void aPasswordIsAWarningThatDoesNotQuoteIt() throws IOException {
        Compiled compiled = compile("password", ORDERS);

        assertTrue(compiled.messages(Diagnostic.Kind.WARNING).stream()
                .anyMatch(message -> message.contains("vidocq.pool.jdbc/orders.password")),
                compiled.diagnostics().toString());
        assertFalse(compiled.messages(Diagnostic.Kind.WARNING).toString().contains("s3cret"));
    }

    @Test
    void aDefinitionWithoutAUrlSaysWhichKeyToSet() throws IOException {
        Compiled compiled = compile("nourl", "@DataSourceDefinition(name = \"jdbc/orders\", className = \"x.Y\")");

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        assertTrue(compiled.messages(Diagnostic.Kind.WARNING).stream()
                .anyMatch(message -> message.contains("vidocq.pool.jdbc/orders.url")),
                compiled.diagnostics().toString());
        assertEquals(List.of(new ResourceDefinition("datasource", "java:comp/env/jdbc/orders",
                "@DataSourceDefinition", Map.of(), Map.of())),
                compiled.definitions());
    }

    /** The tests of a module: the holders of its configured names are in the module already. */
    @Test
    void aDefinitionInTestSourcesLeavesTheConfiguredNamesAlone() throws IOException {
        Compiled compiled = compile("tests", ORDERS, "vidocq.pool.audit.url=jdbc:h2:mem:audit\n");

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        assertEquals(List.of("_jdbc_orders$DataSource.java"), compiled.holders());
    }

    @Test
    void theResourceIsTheSameTwice() throws IOException {
        assertArrayEquals(Files.readAllBytes(compile("a", ORDERS).classes().resolve(DEFINITIONS)),
                Files.readAllBytes(compile("b", ORDERS).classes().resolve(DEFINITIONS)));
    }

    /** What a properties file escapes comes back as written. */
    @Test
    void aValueKeepsItsCharacters() throws IOException {
        Compiled compiled = compile("escaped", """
                @DataSourceDefinition(name = "java:app/été", className = "x.Y",
                        url = "jdbc:h2:mem:o;INIT=SET A=1\\\\;SET B=2", user = " #a:b=c!", properties = {"k=a=b", "flag"})
                """);

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        List<ResourceDefinition> definitions = compiled.definitions();
        assertEquals(1, definitions.size());
        ResourceDefinition definition = definitions.getFirst();
        assertEquals("java:app/été", definition.name());
        assertEquals("jdbc:h2:mem:o;INIT=SET A=1\\;SET B=2", definition.settings().get("url"));
        assertEquals(" #a:b=c!", definition.settings().get("user"));
        assertEquals("a=b", definition.properties().get("k"));
        assertEquals("", definition.properties().get("flag"));
    }

    @Test
    void aNameMayHaveADot() throws IOException {
        Compiled compiled = compile("dotted",
                "@DataSourceDefinition(name = \"java:app/v1.2/orders\", className = \"x.Y\", url = \"jdbc:h2:mem:o\")");

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
        assertEquals("java:app/v1.2/orders", compiled.definitions().getFirst().name());
    }

    /** The name goes into generated Java. */
    @Test
    void aNameWithAQuoteOrABackslashCompiles() throws IOException {
        Compiled compiled = compile("quoted", """
                @DataSourceDefinition(name = "jdbc\\\\or\\"ders", className = "x.Y", url = "jdbc:h2:mem:o")
                """);

        assertTrue(compiled.ok(), compiled.diagnostics().toString());
    }

    @Test
    void aPasswordAmongThePropertiesOrInTheUrlIsAWarningToo() throws IOException {
        int number = 0;
        for (String member : List.of("url = \"jdbc:h2:mem:o\", properties = \"password=s3cret\"",
                "url = \"jdbc:h2:mem:o;PASSWORD=s3cret\"", "url = \"jdbc:postgresql://u:s3cret@db/o\"")) {
            Compiled compiled = compile("secret" + number++,
                    "@DataSourceDefinition(name = \"jdbc/orders\", className = \"x.Y\", " + member + ")");

            String warnings = compiled.messages(Diagnostic.Kind.WARNING).toString();
            assertTrue(warnings.contains("vidocq.pool.jdbc/orders.password"), member + warnings);
            assertFalse(warnings.contains("s3cret"), warnings);
        }
    }

    /** The class is compiled again without its annotation: its password must not stay in the application. */
    @Test
    void theValuesOfADefinitionThatIsGoneAreGone() throws IOException {
        Path resource = compile("gone", ORDERS).classes().resolve(DEFINITIONS);
        assertTrue(Files.exists(resource));
        Files.writeString(root.resolve("gone").resolve("module-info.java"), "module gone { }");

        compileModule(root.resolve("gone"));

        assertEquals("end=0\n", Files.readString(resource));
        assertEquals("", Files.readString(root.resolve("gone/classes").resolve(LINKS)));
    }

    /** A 0 byte definitions file, left by an interrupted build, is emptied too: only a missing file is left alone. */
    @Test
    void aZeroByteDefinitionsFileIsEmptiedToo() throws IOException {
        Path resource = compile("interrupted", ORDERS).classes().resolve(DEFINITIONS);
        assertTrue(Files.exists(resource));
        Files.write(resource, new byte[0]);
        Files.writeString(root.resolve("interrupted").resolve("module-info.java"), "module interrupted { }");

        compileModule(root.resolve("interrupted"));

        assertEquals("end=0\n", Files.readString(resource));
    }

    /** Neither the pool extension nor what opens the pool is in the module graph. */
    @Test
    void aModuleWithoutThePoolExtensionIsTold() throws IOException {
        Path directory = Files.createDirectories(root.resolve("alone"));
        Files.writeString(directory.resolve("module-info.java"),
                "module alone { requires java.sql; requires jakarta.annotation; }");
        Files.writeString(directory.resolve("App.java"), """
                package app;
                import jakarta.annotation.sql.DataSourceDefinition;
                %s
                public class App {}
                """.formatted(ORDERS));

        String messages = compileModule(directory, "App.java").toString();

        assertTrue(messages.contains("java:app/jdbc/orders")
                && messages.contains("requires io.vidocq.runtime.extensions.jakartaee.web.mansart.pool"), messages);
    }

    /** Compiles {@code module-info.java} and {@code sources} of a directory; the messages. */
    private static List<String> compileModule(Path directory, String... sources) throws IOException {
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Path generated = Files.createDirectories(directory.resolve("generated"));
        List<Path> files = new ArrayList<>(List.of(directory.resolve("module-info.java")));
        for (String source : sources) {
            files.add(directory.resolve(source));
        }
        String path = System.getProperty("java.class.path");
        List<Diagnostic<?>> diagnostics = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(null, null, null)) {
            compiler.getTask(null, manager, diagnostics::add, List.of("--module-path", path, "-processorpath", path,
                    "-processor", VidocqDataSourcesProcessor.class.getName(), "-d", classes.toString(), "-s",
                    generated.toString()), null, manager.getJavaFileObjectsFromPaths(files)).call();
        }
        return diagnostics.stream().map(d -> d.getMessage(null)).toList();
    }
}

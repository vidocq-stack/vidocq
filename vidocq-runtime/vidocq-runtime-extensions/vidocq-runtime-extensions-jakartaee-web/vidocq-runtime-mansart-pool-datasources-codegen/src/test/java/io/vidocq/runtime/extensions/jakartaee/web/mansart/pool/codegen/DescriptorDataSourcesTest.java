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

import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The holders of the {@code <data-source>}s of the web descriptors in the output of the compiled module. */
class DescriptorDataSourcesTest {

    private static final String PATH = System.getProperty("java.class.path");
    private static final String WEB_XML = "META-INF/web.xml";
    private static final String BRIDGE = "vidocq-runtime-mansart-pool-webxml-extension";
    private static final String ORDERS = dataSource("java:app/jdbc/orders");

    @TempDir
    private Path root;
    private Path classes;
    private Path generated;
    private final List<Diagnostic<?>> diagnostics = new ArrayList<>();

    @BeforeEach
    void directories() throws IOException {
        classes = Files.createDirectories(root.resolve("classes"));
        generated = Files.createDirectories(root.resolve("generated"));
    }

    private static String dataSource(String name) {
        return "<data-source><description>a <b/></description><name> " + name + " </name>"
                + "<url>jdbc:h2:mem:o</url><password>s3cret</password>"
                + "<property><name>not-this-one</name><value>v</value></property></data-source>";
    }

    private void descriptor(String file, String content) throws IOException {
        Path written = classes.resolve(file);
        Files.createDirectories(written.getParent());
        Files.writeString(written, "<?xml version=\"1.0\"?>\n<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\">"
                + content + "</web-app>");
    }

    /** Compiles a module that requires the pool extension, not the one that reads web.xml. */
    private boolean compile(String annotation, boolean bridge) throws IOException {
        Path module = Files.writeString(root.resolve("module-info.java"), """
                module shop {
                    requires java.sql;
                    requires jakarta.inject;
                    requires io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;
                }
                """);
        Path type = Files.writeString(root.resolve("Shop.java"), """
                package shop;
                import io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.VidocqDataSources;
                %s
                public class Shop {}
                """.formatted(annotation));
        List<String> options = new ArrayList<>(List.of("--module-path", PATH, "-processorpath", PATH, "-processor",
                VidocqDataSourcesProcessor.class.getName(), "-d", classes.toString(), "-s", generated.toString()));
        if (bridge) {
            options.addAll(List.of("-classpath", bridge().toString())); // where Maven puts what no module requires
        }
        return run(options, module, type);
    }

    private boolean run(List<String> options, Path... sources) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            return compiler.getTask(null, files, diagnostics::add, options, null, files.getJavaFileObjects(sources))
                    .call();
        }
    }

    private Path bridge() throws IOException {
        Path output = Files.createDirectories(root.resolve("bridge"));
        Path source = Files.writeString(root.resolve("WebXmlPools.java"), """
                package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml;
                public final class WebXmlPools {}
                """);
        assertTrue(run(List.of("-proc:none", "-d", output.toString()), source), diagnostics.toString());
        return output;
    }

    private List<String> holders() throws IOException {
        try (var files = Files.walk(generated)) {
            return files.filter(Files::isRegularFile).map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    private List<String> messages(Diagnostic.Kind... kinds) {
        return diagnostics.stream().filter(d -> List.of(kinds).contains(d.getKind())).map(d -> d.getMessage(null))
                .toList();
    }

    @Test
    void aDataSourceOfWebXmlGivesItsHolder() throws IOException {
        descriptor(WEB_XML, ORDERS + dataSource("jdbc/audit"));

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of("_jdbc_audit$DataSource.java", "_jdbc_orders$DataSource.java"), holders());
        assertEquals(List.of("jdbc/audit", "jdbc/orders"),
                Files.readAllLines(classes.resolve("META-INF/vidocq/datasources.list")));
        assertTrue(Files.readString(generated.resolve("shop/_jdbc_orders$DataSource.java"))
                .contains("@Named(\"jdbc/orders\")"));
        assertFalse(diagnostics.toString().contains("s3cret"), diagnostics.toString());
        assertFalse(Files.exists(classes.resolve(ResourceDefinitionFile.path("datasource"))),
                "the values stay in web.xml");
    }

    /** Foy reads the one under WEB-INF first, and then a fragment. */
    @Test
    void theDescriptorsAreThoseFoyReads() throws IOException {
        descriptor("WEB-INF/web.xml", ORDERS);
        descriptor(WEB_XML, dataSource("jdbc/unread"));
        descriptor("META-INF/web-fragment.xml", dataSource("jdbc/fragment"));

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of("_jdbc_fragment$DataSource.java", "_jdbc_orders$DataSource.java"), holders());
    }

    @Test
    void aNameDeclaredTwiceHasOneHolder() throws IOException {
        descriptor(WEB_XML, ORDERS);

        assertTrue(compile("@VidocqDataSources(\"jdbc/orders\")", true), diagnostics.toString());

        assertEquals(List.of("_jdbc_orders$DataSource.java"), holders());
    }

    /** Without the extension that opens it, the holder would only fail on first use. */
    @Test
    void withoutTheExtensionThatReadsItTheElementIsAWarning() throws IOException {
        descriptor(WEB_XML, ORDERS);

        assertTrue(compile("", false), diagnostics.toString());

        assertEquals(List.of(), holders());
        String warning = messages(Diagnostic.Kind.WARNING, Diagnostic.Kind.MANDATORY_WARNING).toString();
        assertTrue(warning.contains("java:app/jdbc/orders") && warning.contains(BRIDGE), warning);
    }

    /** The start says what is wrong with a descriptor: the compilation does not hide it, nor fails. */
    @Test
    void aDescriptorThatCannotBeReadIsAWarning() throws IOException {
        descriptor(WEB_XML, "<data-source><name>jdbc/orders</nam></data-source>");

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of(), holders());
        assertTrue(messages(Diagnostic.Kind.WARNING).toString().contains(WEB_XML), diagnostics.toString());
    }

    /** The parser quotes what follows a bare ampersand: the message says where, not what. */
    @Test
    void theWarningOfAnUnreadableDescriptorQuotesNothingOfIt() throws IOException {
        descriptor(WEB_XML, "<data-source><name>jdbc/o</name><password>ab&s3cret</password></data-source>");

        assertTrue(compile("", true), diagnostics.toString());

        String warning = messages(Diagnostic.Kind.WARNING).toString();
        assertTrue(warning.contains(WEB_XML) && warning.contains("line 2"), warning);
        assertFalse(warning.contains("s3cret"), warning);
    }

    /** Foy then reads no fragment, and nothing would open the pool. */
    @Test
    void aMetadataCompleteWebXmlLeavesTheFragmentOut() throws IOException {
        descriptor("META-INF/web-fragment.xml", dataSource("jdbc/fragment"));
        Files.writeString(classes.resolve(WEB_XML), "<web-app metadata-complete=\"true\">" + ORDERS + "</web-app>");

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of("_jdbc_orders$DataSource.java"), holders());
    }

    /** A lookup never has the slash at the end: the start refuses the name. */
    @Test
    void aNameThatEndsWithASlashHasNoHolder() throws IOException {
        descriptor(WEB_XML, dataSource("jdbc/orders/"));

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of(), holders());
    }

    /** A descriptor of the application is no reason to read a file of the build machine. */
    @Test
    void anExternalEntityIsNotRead() throws IOException {
        Path outside = Files.writeString(root.resolve("outside.txt"), "jdbc/leaked");
        Path written = classes.resolve(WEB_XML);
        Files.createDirectories(written.getParent());
        Files.writeString(written, "<!DOCTYPE web-app [<!ENTITY x SYSTEM \"" + outside.toUri() + "\">]>"
                + "<web-app><data-source><name>&x;</name></data-source></web-app>");

        assertTrue(compile("", true), diagnostics.toString());

        assertEquals(List.of(), holders());
        assertFalse(diagnostics.toString().contains("leaked"), diagnostics.toString());
    }

    @Test
    void anotherWebXmlChangesNothing() throws IOException {
        descriptor(WEB_XML, "<servlet><servlet-name>jdbc/no</servlet-name></servlet>");

        assertTrue(compile("", false), diagnostics.toString());

        assertEquals(List.of(), holders());
        assertEquals(List.of(), messages(Diagnostic.Kind.WARNING));
    }
}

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
package io.vidocq.runtime.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** vidocq#232: {@code vidocq:generate} compiles the application's JSP pages with Ibarra. */
class IbarraPagePrecompilationTest {

    private static final String PAGE_INDEX = "io.vidocq.jakartaee.ibarra.spi.PageIndex";
    private static final Set<String> MODULES = Set.of("io.vidocq.jakartaee.ibarra.api", "io.vidocq.jakartaee.ibarra.core",
            "io.vidocq.jakartaee.peano.api", "io.vidocq.jakartaee.peano.core", "jakarta.servlet", "jakarta.servlet.jsp", "jakarta.el");

    @TempDir Path work;

    private final List<String> warnings = new ArrayList<>();

    private Path classes() { return work.resolve("classes"); }

    /** Compiles {@code module-info.java} for module {@code consumer.pages} into {@code classes}. */
    private void module(String... requires) throws Exception {
        Path source = Files.createDirectories(work.resolve("src"));
        var text = new StringBuilder("module consumer.pages {");
        for (String r : requires) text.append(" requires ").append(r).append(';');
        Files.writeString(source.resolve("module-info.java"), text.append(" }").toString());
        Files.createDirectories(classes());
        var errors = new java.io.ByteArrayOutputStream();
        int status = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, errors,
                "--module-path", join(modulePath()), "-d", classes().toString(), source.resolve("module-info.java").toString());
        assertEquals(0, status, errors.toString(StandardCharsets.UTF_8));
    }

    private void resource(String path, String text) throws Exception {
        Path file = classes().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private ModuleDescriptor descriptor() throws Exception {
        try (var in = Files.newInputStream(classes().resolve("module-info.class"))) {
            return ModuleDescriptor.read(in);
        }
    }

    private static Set<String> providers(ModuleDescriptor module, String service) {
        return module.provides().stream().filter(p -> p.service().equals(service))
                .flatMap(p -> p.providers().stream()).collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void an_application_without_pages_is_left_alone() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api");
        byte[] before = Files.readAllBytes(classes().resolve("module-info.class"));

        assertEquals(0, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertEquals(List.of(), warnings);
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(classes().resolve("module-info.class"))));
    }

    @Test
    void the_pages_under_meta_inf_resources_are_compiled_and_indexed() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api");
        resource("META-INF/resources/hello.jsp", "<%= \"hello\" %>");
        resource("META-INF/resources/admin/panel.jsp", "<%= \"panel\" %>");

        assertEquals(2, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertEquals(List.of(), warnings);
        Set<String> index = providers(descriptor(), PAGE_INDEX);
        assertEquals(1, index.size(), "one generated page index: " + index);
        assertTrue(Files.isRegularFile(classes().resolve(index.iterator().next().replace('.', '/') + ".class")));
    }

    /** A forward target kept under the classes root's WEB-INF, out of the client's reach, is a page too. */
    @Test
    void a_page_under_web_inf_is_compiled_too() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api");
        resource("WEB-INF/views/greet.jsp", "<%= \"greet\" %>");

        assertEquals(1, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertEquals(List.of(), warnings);
        assertFalse(providers(descriptor(), PAGE_INDEX).isEmpty());
    }

    /** BUG-20261205-01: the classes hold the tag file, and so does the web root staged from them. */
    @Test
    void a_tag_file_under_web_inf_is_compiled() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api");
        resource("WEB-INF/tags/price.tag", "<%@ tag %>ten euros");
        resource("META-INF/resources/shop.jsp", "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %><t:price/>");

        assertEquals(1, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertEquals(List.of(), warnings);
        assertFalse(providers(descriptor(), PAGE_INDEX).isEmpty());
    }

    @Test
    void pages_without_the_ibarra_api_requirement_are_not_compiled_and_named_in_a_warning() throws Exception {
        module();
        resource("META-INF/resources/hello.jsp", "<%= \"hello\" %>");

        assertEquals(0, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("requires io.vidocq.jakartaee.ibarra.api"), warnings.getFirst());
        assertTrue(providers(descriptor(), PAGE_INDEX).isEmpty());
    }

    /**
     * Vidocq/vidocq#1241: the application requires the Ibarra extension alone, which re-exports the Ibarra API with
     * {@code requires transitive}; its pages are compiled all the same.
     */
    @Test
    void pages_are_compiled_when_the_extension_re_exports_the_ibarra_api() throws Exception {
        Path stub = Files.createDirectories(work.resolve("extension"));
        Files.writeString(stub.resolve("module-info.java"),
                "module consumer.extension { requires transitive io.vidocq.jakartaee.ibarra.api; }");
        var errors = new java.io.ByteArrayOutputStream();
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, errors,
                "--module-path", join(modulePath()), "-d", work.resolve("extension-classes").toString(),
                stub.resolve("module-info.java").toString()), errors.toString(StandardCharsets.UTF_8));
        var withExtension = new ArrayList<>(modulePath());
        withExtension.add(work.resolve("extension-classes"));
        Path source = Files.createDirectories(work.resolve("src"));
        Files.writeString(source.resolve("module-info.java"), "module consumer.pages { requires consumer.extension; }");
        Files.createDirectories(classes());
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, errors,
                "--module-path", join(withExtension), "-d", classes().toString(),
                source.resolve("module-info.java").toString()), errors.toString(StandardCharsets.UTF_8));
        resource("META-INF/resources/hello.jsp", "<%= \"hello\" %>");

        assertEquals(1, IbarraPagePrecompilation.apply(classes(), withExtension, warnings::add));

        assertEquals(List.of(), warnings);
        assertFalse(providers(descriptor(), PAGE_INDEX).isEmpty());
    }

    @Test
    void a_page_that_does_not_translate_fails_the_build() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api");
        resource("META-INF/resources/broken.jsp", "<%@ page import=\"no.such.Type\" %><%= new Type() %>");

        var failure = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));

        assertTrue(failure.getMessage().contains("/broken.jsp") || String.valueOf(failure.getCause()).contains("broken"),
                String.valueOf(failure));
    }

    /** The mojo compiles the pages first, then registers Peano's accessors: both services survive. */
    @Test
    void the_peano_registration_after_the_pages_keeps_the_page_index() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api", "io.vidocq.jakartaee.peano.api");
        resource("META-INF/resources/el.jsp", "${param.x}");

        assertEquals(1, IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add));
        PeanoAccessorRegistration.apply(classes());

        assertFalse(providers(descriptor(), PAGE_INDEX).isEmpty(), "the page index survives the Peano rewrite");
    }

    /**
     * A recompile that compiles nothing runs both steps again on the descriptor they completed. It stays as it was,
     * byte for byte: {@code vidocq:dev} compares the classes by content, and swaps the layer when the descriptor
     * changed (BUG-20261117-02).
     */
    @Test
    void the_pages_and_the_peano_registration_run_again_leave_the_descriptor_as_it_was() throws Exception {
        module("io.vidocq.jakartaee.ibarra.api", "io.vidocq.jakartaee.peano.api");
        resource("META-INF/resources/el.jsp", "${param.x}");
        accessorProvider("consumer.pages.Bean__PeanoAccessors");
        IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add);
        assertEquals(1, PeanoAccessorRegistration.apply(classes()));
        byte[] completed = Files.readAllBytes(classes().resolve("module-info.class"));

        IbarraPagePrecompilation.apply(classes(), modulePath(), warnings::add);
        assertEquals(0, PeanoAccessorRegistration.apply(classes()));

        byte[] again = Files.readAllBytes(classes().resolve("module-info.class"));
        assertEquals(services(completed), services(again), "the services the module provides, in the file's order");
        assertArrayEquals(completed, again);
    }

    /** The services a compiled descriptor provides, in the order of the file. */
    private static List<String> services(byte[] descriptor) {
        return ClassFile.of().parse(descriptor).findAttribute(Attributes.module()).orElseThrow().provides().stream()
                .map(provide -> provide.provides().asSymbol().displayName())
                .toList();
    }

    /** A Peano fragment and the compiled provider it names, as Peano's annotation processor leaves them. */
    private void accessorProvider(String provider) throws Exception {
        resource("META-INF/peano/accessor-providers/" + provider + ".txt",
                "provides io.vidocq.jakartaee.peano.spi.AccessorProvider with " + provider + ";\n");
        Path file = classes().resolve(provider.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, ClassFile.of().build(ClassDesc.of(provider), type -> type
                .withFlags(ClassFile.ACC_PUBLIC)
                .withInterfaceSymbols(ClassDesc.of("io.vidocq.jakartaee.peano.spi.AccessorProvider"))));
    }

    /** The explicit modules of the test class path the pages compile against. */
    private static List<Path> modulePath() throws Exception {
        var jars = new ArrayList<Path>();
        for (String item : System.getProperty("java.class.path").split(File.pathSeparator, -1)) {
            if (!item.endsWith(".jar")) continue;
            try (var jar = new JarFile(item)) {
                if (jar.getJarEntry("module-info.class") != null) jars.add(Path.of(item));
            }
        }
        return ModuleFinder.of(jars.toArray(Path[]::new)).findAll().stream()
                .filter(r -> MODULES.contains(r.descriptor().name()))
                .map(r -> Path.of(r.location().orElseThrow())).sorted().toList();
    }

    private static String join(List<Path> paths) {
        return String.join(File.pathSeparator, paths.stream().map(Path::toString).toList());
    }
}

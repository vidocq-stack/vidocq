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

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleExportInfo;
import java.lang.classfile.attribute.ModuleProvideInfo;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.lang.constant.PackageDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The providers {@code META-INF/services} lists for classes of the module, declared in its compiled descriptor: on the
 * module path a named module is asked for its providers through its descriptor only, so a generated class listed in a
 * services file alone is never found there, and the brick that needs it falls back to reflection.
 */
class ApplicationProvidesTest {

    private static final String COMPONENTS = "io.vidocq.jakartaee.vauban.api.VaubanComponentProvider";
    private static final String ROUTES = "io.vidocq.jakartaee.cassini.spi.gen.RouteProvider";
    /** The name of the Heisenberg service before the coordinates moved (Vidocq/vidocq#1477): no module exports it. */
    private static final String RENAMED = "io.vidocq.heisenberg.spi.gen.FaultToleranceCompanion";
    /** A class the Heisenberg processor generates, listed under {@link #RENAMED} by a build of 0.5. */
    private static final String POLICIES = "com.acme.shop.web.Cart$$HeisenbergPolicies";
    /** The module the application requires, exporting the packages of {@link #COMPONENTS} and {@link #ROUTES}. */
    private static final String BRICKS = "acme.bricks";

    @TempDir
    Path classes;

    @TempDir
    Path modulePath;

    private final List<String> warnings = new ArrayList<>();

    @Test
    void declaresEachServiceTheModuleProvidesInItsServicesFiles() throws IOException {
        descriptor();
        classFile("com.acme.shop._VaubanComponents");
        classFile("com.acme.shop.web.Cart$$CassiniRoutes");
        services(COMPONENTS, "com.acme.shop._VaubanComponents");
        services(ROUTES, "# generated", "com.acme.shop.web.Cart$$CassiniRoutes  # the cart", "");

        List<String> added = declare();

        ModuleDescriptor md = read();
        assertEquals(List.of("com.acme.shop._VaubanComponents"), providersOf(md, COMPONENTS));
        assertEquals(List.of("com.acme.shop.web.Cart$$CassiniRoutes"), providersOf(md, ROUTES));
        assertEquals(List.of(ROUTES + " with com.acme.shop.web.Cart$$CassiniRoutes",
                COMPONENTS + " with com.acme.shop._VaubanComponents"), added);
    }

    @Test
    void aSecondRunChangesNothing() throws IOException {
        descriptor();
        classFile("com.acme.shop._VaubanComponents");
        services(COMPONENTS, "com.acme.shop._VaubanComponents");
        declare();
        byte[] once = Files.readAllBytes(classes.resolve("module-info.class"));

        List<String> added = declare();

        assertEquals(List.of(), added);
        assertArrayEquals(once, Files.readAllBytes(classes.resolve("module-info.class")));
    }

    @Test
    void keepsTheProvidesTheDeveloperWrote() throws IOException {
        descriptor(ModuleProvideInfo.of(ClassDesc.of(COMPONENTS), ClassDesc.of("com.acme.shop.Handwritten")));
        classFile("com.acme.shop.Handwritten");
        classFile("com.acme.shop._VaubanComponents");
        services(COMPONENTS, "com.acme.shop._VaubanComponents", "com.acme.shop.Handwritten");

        List<String> added = declare();

        assertEquals(List.of("com.acme.shop.Handwritten", "com.acme.shop._VaubanComponents"),
                providersOf(read(), COMPONENTS));
        assertEquals(List.of(COMPONENTS + " with com.acme.shop._VaubanComponents"), added);
    }

    @Test
    void leavesOutTheProvidersOfOtherModules() throws IOException {
        descriptor();
        services(COMPONENTS, "org.library._VaubanComponents");
        byte[] before = Files.readAllBytes(classes.resolve("module-info.class"));

        List<String> added = declare();

        assertEquals(List.of(), added);
        assertArrayEquals(before, Files.readAllBytes(classes.resolve("module-info.class")));
    }

    @Test
    void leavesOutAServiceTheModuleDoesNotReadAndSaysSo() throws IOException {
        // BUG-20270101-52: a services file an earlier build left in target/classes, for a service renamed since
        descriptor();
        classFile("com.acme.shop._VaubanComponents");
        classFile(POLICIES);
        services(COMPONENTS, "com.acme.shop._VaubanComponents");
        services(RENAMED, POLICIES);

        List<String> added = declare();

        ModuleDescriptor md = read();
        assertEquals(List.of(COMPONENTS + " with com.acme.shop._VaubanComponents"), added);
        assertEquals(List.of(), providersOf(md, RENAMED));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("META-INF/services/" + RENAMED), warnings.toString());
        assertTrue(warnings.getFirst().contains("mvn clean"), warnings.toString());
    }

    @Test
    void aModulePathItCannotReadLeavesEveryServiceDeclaredAndSaysSo() throws IOException {
        descriptor();
        classFile(POLICIES);
        services(RENAMED, POLICIES);
        module(modulePath.resolve("twice"), BRICKS, List.of());

        List<String> added = declare();

        assertEquals(List.of(RENAMED + " with " + POLICIES), added);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("every service its files list is declared"), warnings.toString());
    }

    @Test
    void doesNothingWithoutADescriptor() throws IOException {
        classFile("com.acme.shop._VaubanComponents");
        services(COMPONENTS, "com.acme.shop._VaubanComponents");

        assertEquals(List.of(), declare());
        assertFalse(Files.exists(classes.resolve("module-info.class")));
    }

    @Test
    void doesNothingWithoutServices() throws IOException {
        descriptor();
        byte[] before = Files.readAllBytes(classes.resolve("module-info.class"));

        assertEquals(List.of(), declare());
        assertTrue(Arrays.equals(before, Files.readAllBytes(classes.resolve("module-info.class"))));
    }

    @Test
    void doesNothingWithoutAnOutputDirectory() throws IOException {
        assertEquals(List.of(),
                ApplicationProvides.declare(classes.resolve("absent"), List.of(modulePath), warnings::add));
    }

    private void descriptor(ModuleProvideInfo... provides) throws IOException {
        byte[] bytes = ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of("com.acme.shop"), mb -> {
            mb.requires(ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null));
            mb.requires(ModuleRequireInfo.of(ModuleDesc.of(BRICKS), 0, null));
            for (ModuleProvideInfo p : provides) {
                mb.provides(p);
            }
        }));
        Files.write(classes.resolve("module-info.class"), bytes);
    }

    /** Runs the goal's work on {@link #classes}, the module {@link #BRICKS} on its module path. */
    private List<String> declare() throws IOException {
        module(modulePath.resolve("bricks"), BRICKS, List.of(COMPONENTS, ROUTES));
        return ApplicationProvides.declare(classes, List.of(modulePath), warnings::add);
    }

    /** The exploded module {@code name} in {@code dir}, exporting the package of each of {@code types}. */
    private static void module(Path dir, String name, List<String> types) throws IOException {
        Files.createDirectories(dir);
        for (String type : types) {
            classFile(dir, type);
        }
        Files.write(dir.resolve("module-info.class"), ClassFile.of().buildModule(ModuleAttribute.of(
                ModuleDesc.of(name), mb -> {
                    mb.requires(ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null));
                    for (String type : types) {
                        mb.exports(ModuleExportInfo.of(PackageDesc.of(type.substring(0, type.lastIndexOf('.'))), 0));
                    }
                })));
    }

    private void classFile(String binaryName) throws IOException {
        classFile(classes, binaryName);
    }

    private static void classFile(Path root, String binaryName) throws IOException {
        Path file = root.resolve(binaryName.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, ClassFile.of().build(ClassDesc.of(binaryName), clb -> { }));
    }

    private void services(String service, String... lines) throws IOException {
        Path file = classes.resolve("META-INF/services").resolve(service);
        Files.createDirectories(file.getParent());
        Files.write(file, List.of(lines));
    }

    private ModuleDescriptor read() throws IOException {
        return ModuleDescriptor.read(ByteBuffer.wrap(Files.readAllBytes(classes.resolve("module-info.class"))));
    }

    private static List<String> providersOf(ModuleDescriptor md, String service) {
        return md.provides().stream().filter(p -> p.service().equals(service)).findFirst()
                .map(ModuleDescriptor.Provides::providers).orElse(List.of());
    }
}

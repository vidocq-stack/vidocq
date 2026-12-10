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
package io.vidocq.runtime.core;

import io.vidocq.vauban.classloader.VaubanClassLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application layer of an in-process test: one module made of the test output over the main output, with its
 * packages opened to the test libraries.
 */
@DisplayName("TestApplicationLayer — the application's module, test classes included")
class TestApplicationLayerTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("the module holds the main and the test packages")
    void theModuleHoldsTheMainAndTheTestPackages() throws Exception {
        try (var layer = layer()) {
            assertEquals("acme.app", layer.module().getName());
            assertEquals(Set.of("acme.app", "acme.app.test"), layer.module().getPackages());
        }
    }

    @Test
    @DisplayName("a test class loads from the layer, in the application's module")
    void theTestClassLoadsFromTheLayer() throws Exception {
        try (var layer = layer()) {
            var test = Class.forName("acme.app.test.MainTest", false, layer.loader());

            assertSame(layer.module(), test.getModule());
            assertInstanceOf(VaubanClassLoader.class, layer.loader());
        }
    }

    @Test
    @DisplayName("every package, the test ones too, is opened to the given module")
    void everyPackageIsOpenedToTheGivenModule() throws Exception {
        var junit = getClass().getClassLoader().getUnnamedModule();
        try (var layer = layer()) {
            layer.openTo(junit);

            assertTrue(layer.module().canRead(junit));
            assertTrue(layer.module().isOpen("acme.app", junit));
            assertTrue(layer.module().isOpen("acme.app.test", junit));
        }
    }

    @Test
    @DisplayName("two layers over the same roots are distinct")
    void twoLayersOverTheSameRootsAreDistinct() throws Exception {
        try (var first = layer(); var second = layer()) {
            assertNotSame(first.loader(), second.loader());
            assertSame(first.loader(), Class.forName("acme.app.Main", false, first.loader()).getClassLoader());
            assertSame(second.loader(), Class.forName("acme.app.Main", false, second.loader()).getClassLoader());
        }
    }

    @Test
    @DisplayName("roots without a module fail with Vauban's message")
    void aDirectoryWithoutAModuleFailsWithVaubansMessage() throws Exception {
        var test = dir.resolve("test-classes");
        writeClass(test, "acme.app.test.MainTest");

        var failure = assertThrows(IOException.class, () -> TestApplicationLayer.create(List.of(test),
                dir.resolve("merged"), List.of()));

        assertTrue(failure.getMessage().startsWith("No Java module found on the application path"),
                failure.getMessage());
    }

    /** {@code module acme.app} with {@code acme.app.Main} as main output, {@code acme.app.test.MainTest} as test. */
    TestApplicationLayer layer() throws IOException {
        var main = dir.resolve("classes");
        if (Files.notExists(main)) {
            Files.createDirectories(main);
            Files.write(main.resolve("module-info.class"), ClassFile.of().buildModule(
                    ModuleAttribute.of(ModuleDesc.of("acme.app"), mb -> mb.requires(
                            ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)))));
            writeClass(main, "acme.app.Main");
            writeClass(dir.resolve("test-classes"), "acme.app.test.MainTest");
        }
        return TestApplicationLayer.create(List.of(dir.resolve("test-classes"), main), dir.resolve("merged"),
                List.of());
    }

    static void writeClass(Path root, String name) throws IOException {
        var file = root.resolve(name.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, ClassFile.of().build(ClassDesc.of(name),
                cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER)));
    }
}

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

import io.vidocq.jakartaee.vauban.classloader.VaubanClassLoader;
import io.vidocq.runtime.spi.ApplicationLayer;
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
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    @DisplayName("activate makes it the installed layer, under the origin test layer")
    void activateMakesItTheInstalledLayer() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var layer = layer()) {
            layer.activate();
            try {
                assertSame(layer.loader(), Thread.currentThread().getContextClassLoader());
                assertSame(layer.layer(), VidocqAppLayer.installedLayer());
                assertTrue(VidocqAppLayer.alreadyInLayer());
                assertEquals("test layer", VidocqAppLayer.installation().origin());
            } finally {
                layer.deactivate();
            }
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    /**
     * An extension that declares something for the application by default asks the runtime for the application
     * module: Noether's unit of the {@code vidocq.persistence.*} keys scans that module for its entities. Under
     * {@code @VidocqTest} nothing called {@code Vidocq.run} and no property names the module, so the runtime knew none,
     * and the unit managed no entity (BUG-20261223-02).
     */
    @Test
    @DisplayName("while active, its module is the application module the extensions see")
    void whileActiveItsModuleIsTheApplicationModule() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var layer = layer()) {
            layer.activate();
            try {
                assertSame(layer.module(), ApplicationLayer.applicationModule().orElse(null));
            } finally {
                layer.deactivate();
            }

            assertNotSame(layer.module(), ApplicationLayer.applicationModule().orElse(null),
                    "a deactivated layer is no longer the application's");
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("deactivate restores the context class loader of before activate")
    void deactivateRestoresTheLoaderOfBeforeActivate() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var layer = layer()) {
            layer.activate();
            layer.deactivate();

            assertSame(before, Thread.currentThread().getContextClassLoader());
            assertNull(VidocqAppLayer.installedLayer());
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("activating a second layer replaces the first, and its deactivate restores the loader of before both")
    void activatingASecondLayerReplacesTheFirst() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var first = layer(); var second = layer()) {
            first.activate();
            second.activate();
            try {
                assertSame(second.layer(), VidocqAppLayer.installedLayer());
            } finally {
                second.deactivate();
            }

            assertSame(before, Thread.currentThread().getContextClassLoader());
            assertNull(VidocqAppLayer.installedLayer());
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("activate over a layer that is not a test layer is refused")
    void activateOverANonTestLayerIsRefused() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var layer = layer()) {
            var application = dir.resolve("application");
            Files.createDirectories(application);
            Files.write(application.resolve("module-info.class"), ClassFile.of().buildModule(
                    ModuleAttribute.of(ModuleDesc.of("acme.other"), mb -> mb.requires(
                            ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)))));
            writeClass(application, "acme.other.Other");
            var previous = System.setProperty(VidocqAppLayer.APP_PATH_PROPERTY, application.toString());
            try {
                assertTrue(VidocqAppLayer.installIfConfigured());

                var refusal = assertThrows(IllegalStateException.class, layer::activate);

                assertTrue(refusal.getMessage().contains("already installed"), refusal.getMessage());
                assertTrue(refusal.getMessage().contains("@VidocqTest"), refusal.getMessage());
                assertNotSame(layer.layer(), VidocqAppLayer.installedLayer());
            } finally {
                VidocqAppLayer.resetForReload();
                if (previous == null) {
                    System.clearProperty(VidocqAppLayer.APP_PATH_PROPERTY);
                } else {
                    System.setProperty(VidocqAppLayer.APP_PATH_PROPERTY, previous);
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("a layer created while another is active delegates to the loader of before the first, not to it")
    void aLayerCreatedWhileAnotherIsActiveHasTheLoaderOfBeforeAsParent() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try (var first = layer()) {
            first.activate();
            try (var second = layer()) {
                assertSame(before, second.loader().getParent());
            } finally {
                first.deactivate();
            }
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("closing the active layer deactivates it")
    void closingTheActiveLayerDeactivatesIt() throws Exception {
        var before = Thread.currentThread().getContextClassLoader();
        try {
            var layer = layer();
            layer.activate();

            layer.close();

            assertSame(before, Thread.currentThread().getContextClassLoader());
            assertNull(VidocqAppLayer.installedLayer());
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("a closed layer cannot be activated")
    void aClosedLayerCannotBeActivated() throws Exception {
        var layer = layer();
        layer.close();

        assertThrows(IllegalStateException.class, layer::activate);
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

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

import io.vidocq.runtime.codegen.commons.ModuleInfoRequirements;
import io.vidocq.runtime.codegen.commons.Requirement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ModuleDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#1241: an extension that re-exports its API modules with {@code requires transitive} spares the
 * application a {@code requires} per module, and {@code vidocq:check-module-info} must read the jars of the
 * dependencies to know it.
 */
class ProjectModuleFinderTest {

    /** A named module jar: {@code module-info.class} with one {@code requires} of {@code target}. */
    private static Path moduleJar(Path dir, String name, String target, boolean transitive) throws IOException {
        byte[] descriptor = ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of(name), mb -> {
            mb.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null);
            if (target != null) {
                mb.requires(ModuleDesc.of(target), transitive ? ClassFile.ACC_TRANSITIVE : 0, null);
            }
        }));
        Path jar = dir.resolve(name + ".jar");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream jos = new JarOutputStream(out)) {
            jos.putNextEntry(new JarEntry("module-info.class"));
            jos.write(descriptor);
            jos.closeEntry();
        }
        return jar;
    }

    @Test
    void theFinderReadsTheDescriptorOfAModuleJar(@TempDir Path dir) throws IOException {
        var finder = ProjectModuleFinder.of(List.of(moduleJar(dir, "io.ext", "io.api", true)));

        assertTrue(finder.apply("io.ext").orElseThrow().requires().stream()
                .anyMatch(r -> r.name().equals("io.api")
                        && r.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)));
    }

    @Test
    void theFinderReadsAnExplodedModuleOfTheReactor(@TempDir Path dir) throws IOException {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Files.write(classes.resolve("module-info.class"), ClassFile.of().buildModule(
                ModuleAttribute.of(ModuleDesc.of("io.ext"), mb -> {
                    mb.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null);
                    mb.requires(ModuleDesc.of("io.api"), ClassFile.ACC_TRANSITIVE, null);
                })));

        assertTrue(ProjectModuleFinder.of(List.of(classes)).apply("io.ext").isPresent());
    }

    @Test
    void anUnknownModuleHasNoDescriptor(@TempDir Path dir) throws IOException {
        var finder = ProjectModuleFinder.of(List.of(moduleJar(dir, "io.ext", null, false)));

        assertTrue(finder.apply("io.other").isEmpty());
    }

    @Test
    void aFileThatIsNotAModuleIsSkipped(@TempDir Path dir) throws IOException {
        Path notAJar = Files.writeString(dir.resolve("broken.jar"), "not a zip");

        assertTrue(ProjectModuleFinder.of(List.of(notAJar, dir.resolve("absent.jar"))).apply("x").isEmpty());
    }

    @Test
    void theApplicationNeedsNoRequiresForWhatItsExtensionReExports(@TempDir Path dir) throws IOException {
        var finder = ProjectModuleFinder.of(List.of(moduleJar(dir, "io.ext", "io.api", true)));
        ModuleDescriptor app = ModuleDescriptor.newModule("io.app").requires("io.ext").build();

        assertEquals(List.of(), ModuleInfoRequirements.missing(app,
                Set.of(Requirement.requires("io.api", "the generated adapters")), finder));
    }
}

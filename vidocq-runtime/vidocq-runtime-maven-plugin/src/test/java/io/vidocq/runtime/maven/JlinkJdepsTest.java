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
import java.io.OutputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code jdeps} run of {@code vidocq:jlink}: what it returns, and what a failure says. */
class JlinkJdepsTest {

    @TempDir
    Path stage;

    @Test
    void returnsTheModulesTheApplicationNeeds() throws IOException {
        Path app = application("java.base");

        assertEquals("java.base", VidocqJlinkMojo.moduleDeps(stage, app));
    }

    @Test
    void aFailureCarriesWhatJdepsPrinted() throws IOException {
        // BUG-20270101-52: jdeps prints its error on its standard output, and the goal showed its empty stderr only
        Path app = application("gone.module");

        IOException e = assertThrows(IOException.class, () -> VidocqJlinkMojo.moduleDeps(stage, app));

        assertTrue(e.getMessage().startsWith("jdeps failed (rc=2): "), e.getMessage());
        assertTrue(e.getMessage().contains("Module gone.module not found, required by acme.app"), e.getMessage());
    }

    /** The jar of the module {@code acme.app}, requiring {@code required}, in the stage. */
    private Path application(String required) throws IOException {
        byte[] descriptor = ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of("acme.app"), mb -> {
            mb.requires(ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null));
            if (!"java.base".equals(required)) {
                mb.requires(ModuleRequireInfo.of(ModuleDesc.of(required), 0, null));
            }
        }));
        Path jar = stage.resolve("app.jar");
        try (OutputStream out = Files.newOutputStream(jar); var zip = new JarOutputStream(out)) {
            zip.putNextEntry(new JarEntry("module-info.class"));
            zip.write(descriptor);
            zip.putNextEntry(new JarEntry("acme/app/Main.class"));
            zip.write(ClassFile.of().build(ClassDesc.of("acme.app.Main"), _ -> { }));
        }
        return jar;
    }
}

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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleProvideInfo;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The providers an application module's {@code META-INF/services} files list for its own classes and its descriptor
 * does not declare: on the module path they are not found, and the bricks fall back to reflection (BUG-20261221-52).
 */
class UndeclaredProvidersTest {

    private static final String SERVICE = "java.lang.Runnable";

    @Test
    @DisplayName("a generated provider in the services file and not in the descriptor is undeclared")
    void aProviderOnlyTheServicesFileListsIsUndeclared(@TempDir Path dir) throws Exception {
        Module module = module(dir, false, "# generated", "acme.app.Task$$Gen", "org.other.Elsewhere");

        assertEquals(Map.of(SERVICE, List.of("acme.app.Task$$Gen")), UndeclaredProviders.of(module));
    }

    @Test
    @DisplayName("a provider the descriptor declares is not reported")
    void aDeclaredProviderIsFine(@TempDir Path dir) throws Exception {
        assertEquals(Map.of(), UndeclaredProviders.of(module(dir, true, "acme.app.Task$$Gen")));
    }

    @Test
    @DisplayName("no module, an unnamed one, or one without services files: nothing to report")
    void nothingToReportWithoutServices(@TempDir Path dir) throws Exception {
        assertEquals(Map.of(), UndeclaredProviders.of(null));
        assertEquals(Map.of(), UndeclaredProviders.of(getClass().getClassLoader().getUnnamedModule()));
        assertEquals(Map.of(), UndeclaredProviders.of(module(dir, false)));
    }

    @Test
    @DisplayName("the warning names the module, each directive and the goal that declares them")
    void theMessageNamesTheDirectivesAndTheGoal() {
        String message = UndeclaredProviders.message("acme.app",
                Map.of(SERVICE, List.of("acme.app.Task$$Gen", "acme.app.Other$$Gen")));

        assertTrue(message.contains("acme.app"), message);
        assertTrue(message.contains("provides java.lang.Runnable with acme.app.Task$$Gen, acme.app.Other$$Gen"), message);
        assertTrue(UndeclaredProviders.HINT.contains("vidocq:module-provides"), UndeclaredProviders.HINT);
    }

    /** {@code acme.app} with the class {@code acme.app.Task$$Gen}, and a services file of {@code lines} if any. */
    private static Module module(Path dir, boolean declared, String... lines) throws Exception {
        Path root = Files.createDirectories(dir.resolve("acme.app"));
        Files.createDirectories(root.resolve("acme/app"));
        Files.write(root.resolve("acme/app/Task$$Gen.class"), ClassFile.of().build(ClassDesc.of("acme.app.Task$$Gen"),
                cb -> cb.withFlags(ClassFile.ACC_PUBLIC).withInterfaceSymbols(ClassDesc.of(SERVICE))));
        Files.write(root.resolve("module-info.class"), ClassFile.of().buildModule(
                ModuleAttribute.of(ModuleDesc.of("acme.app"), mb -> {
                    mb.requires(ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null));
                    if (declared) {
                        mb.provides(ModuleProvideInfo.of(ClassDesc.of(SERVICE), ClassDesc.of("acme.app.Task$$Gen")));
                    }
                })));
        if (lines.length > 0) {
            Path services = Files.createDirectories(root.resolve("META-INF/services"));
            Files.write(services.resolve(SERVICE), List.of(lines));
        }
        var config = ModuleLayer.boot().configuration().resolve(ModuleFinder.of(root), ModuleFinder.of(),
                Set.of("acme.app"));
        var layer = ModuleLayer.boot().defineModulesWithOneLoader(config, ClassLoader.getSystemClassLoader());
        return layer.findModule("acme.app").orElseThrow();
    }
}

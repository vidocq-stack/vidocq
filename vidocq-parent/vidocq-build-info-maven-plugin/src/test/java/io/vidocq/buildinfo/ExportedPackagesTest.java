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
package io.vidocq.buildinfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a module exports to every module is its public API (Vidocq/vidocq#288): the packages of its compiled
 * {@code module-info.class} that no {@code exports ... to} narrows, those named {@code internal} left out.
 */
class ExportedPackagesTest {

    @TempDir
    Path dir;

    @Test
    void anUnqualifiedExportIsPublicApi() throws Exception {
        Path classes = CompiledModule.in(dir, """
                module com.acme.api {
                    exports com.acme.api;
                    exports com.acme.api.settings;
                }
                """, "com.acme.api", "com.acme.api.settings");

        assertEquals(List.of("com.acme.api", "com.acme.api.settings"), ExportedPackages.of(classes));
    }

    @Test
    void anExportToNamedModulesIsNotApi() throws Exception {
        Path classes = CompiledModule.in(dir, """
                module com.acme.core {
                    exports com.acme.core;
                    exports com.acme.core.spi to com.acme.friend, com.acme.other;
                    exports com.acme.core.hidden to
                            com.acme.friend;
                }
                """, "com.acme.core", "com.acme.core.spi", "com.acme.core.hidden");

        assertEquals(List.of("com.acme.core"), ExportedPackages.of(classes));
    }

    @Test
    void aPackageNamedInternalIsNotApiEvenWhenExportedToEveryModule() throws Exception {
        Path classes = CompiledModule.in(dir, """
                module com.acme.core {
                    exports com.acme.core;
                    exports com.acme.core.internal;
                    exports com.acme.internal.codec;
                    exports com.acme.core.internals;
                }
                """, "com.acme.core", "com.acme.core.internal", "com.acme.internal.codec", "com.acme.core.internals");

        assertEquals(List.of("com.acme.core", "com.acme.core.internals"), ExportedPackages.of(classes));
    }

    @Test
    void theInternalConventionIsASegmentOfThePackageName() {
        assertTrue(ExportedPackages.isInternal("io.vidocq.foy.core.internal"));
        assertTrue(ExportedPackages.isInternal("io.vidocq.internal.web"));
        assertFalse(ExportedPackages.isInternal("io.vidocq.foy.internals"));
        assertFalse(ExportedPackages.isInternal("io.vidocq.foy.spi.session"));
    }

    @Test
    void noDescriptorMeansNothingIsExported() throws IOException {
        assertEquals(List.of(), ExportedPackages.of(Files.createDirectories(dir.resolve("classes"))));
    }

    @Test
    void aModuleThatExportsNothingHasNoApi() throws Exception {
        Path classes = CompiledModule.in(dir, "module com.acme.app { }\n");

        assertEquals(List.of(), ExportedPackages.of(classes));
    }
}

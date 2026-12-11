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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the main output of a module is, from the test output of a build or of an IDE. */
class TestLayerFacadeMainRootTest {

    private static final String MODULE_PATH = "jdk.module.path";

    private final String modulePath = System.getProperty(MODULE_PATH);

    @TempDir
    Path dir;

    @AfterEach
    void restore() {
        if (modulePath == null) {
            System.clearProperty(MODULE_PATH);
        } else {
            System.setProperty(MODULE_PATH, modulePath);
        }
    }

    @Test
    void mavenPutsClassesNextToTestClasses() throws IOException {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Path tests = Files.createDirectories(dir.resolve("target/test-classes"));

        assertEquals(Optional.of(classes), TestLayerFacade.mainRoot(tests));
    }

    @Test
    void intelliJPutsTheProductionOutputOfTheSameModuleNextToTheTestOne() throws IOException {
        Files.createDirectories(dir.resolve("out/production/other"));
        Path production = Files.createDirectories(dir.resolve("out/production/acme"));
        Path tests = Files.createDirectories(dir.resolve("out/test/acme"));
        System.setProperty(MODULE_PATH, "");

        assertEquals(Optional.of(production), TestLayerFacade.mainRoot(tests));
    }

    @Test
    void severalModuleOutputsOnTheModulePathAreNotToldApart() throws IOException {
        Path sibling = module("sibling");
        Path other = module("other");
        Path tests = Files.createDirectories(dir.resolve("elsewhere/acme-tests"));
        System.setProperty(MODULE_PATH, sibling + File.pathSeparator + other);

        assertFalse(TestLayerFacade.mainRoot(tests).isPresent());
    }

    @Test
    void theOnlyModuleOutputOnTheModulePathIsTheMainOutput() throws IOException {
        Path only = module("acme");
        Path tests = Files.createDirectories(dir.resolve("elsewhere/acme-tests"));
        System.setProperty(MODULE_PATH, only + File.pathSeparator + Files.createDirectories(dir.resolve("lib")));

        assertTrue(TestLayerFacade.mainRoot(tests).isPresent());
    }

    @Test
    void anIdeLayoutWithoutTheProductionOutputFallsBackToTheModulePath() throws IOException {
        Path tests = Files.createDirectories(dir.resolve("out/test/acme"));
        System.setProperty(MODULE_PATH, "");

        assertFalse(TestLayerFacade.mainRoot(tests).isPresent());
    }

    @Test
    void aTestOutputOutsideAnOutTestDirectoryHasNoProductionSibling() throws IOException {
        Files.createDirectories(dir.resolve("build/production/acme"));
        Path tests = Files.createDirectories(dir.resolve("build/other/acme"));
        System.setProperty(MODULE_PATH, "");

        assertFalse(TestLayerFacade.mainRoot(tests).isPresent());
    }

    @Test
    void theTestOutputItselfIsNotAMainOutputOnTheModulePath() throws IOException {
        Path tests = module("acme-tests");
        System.setProperty(MODULE_PATH, tests.toString());

        assertFalse(TestLayerFacade.mainRoot(tests).isPresent());
    }

    private Path module(String name) throws IOException {
        Path module = Files.createDirectories(dir.resolve("modules").resolve(name));
        Files.write(module.resolve("module-info.class"), new byte[0]);
        return module;
    }
}

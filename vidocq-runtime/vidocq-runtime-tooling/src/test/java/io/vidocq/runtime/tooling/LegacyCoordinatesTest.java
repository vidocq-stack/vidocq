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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#1477: the names of 0.5 (a brick's groupId, Java module and packages right under {@code io.vidocq},
 * the extensions in {@code io.vidocq.runtime.extensions.jakartaee.core} and {@code .web}) move to the family of the
 * specification. The same mapping as the script that renamed the repository.
 */
class LegacyCoordinatesTest {

    @Test
    void aBrickGroupIdTakesItsFamily() {
        assertEquals("<groupId>io.vidocq.jakartaee.cassini</groupId>",
                LegacyCoordinates.rewrite("<groupId>io.vidocq.cassini</groupId>"));
        assertEquals("<groupId>io.vidocq.microprofile.ravel</groupId>",
                LegacyCoordinates.rewrite("<groupId>io.vidocq.ravel</groupId>"));
        assertEquals("<groupId>io.vidocq.transport.chappe</groupId>",
                LegacyCoordinates.rewrite("<groupId>io.vidocq.chappe</groupId>"));
    }

    @Test
    void theCoreAndWebExtensionsMergeIntoJakartaee() {
        assertEquals("<groupId>io.vidocq.runtime.extensions.jakartaee</groupId>",
                LegacyCoordinates.rewrite("<groupId>io.vidocq.runtime.extensions.jakartaee.core</groupId>"));
        assertEquals("requires io.vidocq.runtime.extensions.jakartaee.foy;",
                LegacyCoordinates.rewrite("requires io.vidocq.runtime.extensions.jakartaee.web.foy;"));
    }

    @Test
    void javaModulesAndPackagesMoveToo() {
        assertEquals("requires io.vidocq.microprofile.ravel.api;\nrequires transitive io.vidocq.jakartaee.vauban.api;",
                LegacyCoordinates.rewrite("requires io.vidocq.ravel.api;\nrequires transitive io.vidocq.vauban.api;"));
        assertEquals("import io.vidocq.transport.chappe.server.HttpServer;\nimport static io.vidocq.jakartaee.foy.Foy.*;",
                LegacyCoordinates.rewrite("import io.vidocq.chappe.server.HttpServer;\nimport static io.vidocq.foy.Foy.*;"));
        assertEquals("io/vidocq/jakartaee/vauban/api/Proxy", LegacyCoordinates.rewrite("io/vidocq/vauban/api/Proxy"));
    }

    /** Vidocq/vidocq#764, BUG-20270101-10: the repackaged H2 jar lost the word module; its Java module did not. */
    @Test
    void theRepackagedH2ArtifactLosesTheWordModule() {
        String pom = """
                <groupId>io.vidocq.runtime.extensions.module.repackaged</groupId>
                <artifactId>vidocq-runtime-h2-module-repackaged</artifactId>
                requires com.h2database;
                """;
        assertEquals("""
                <groupId>io.vidocq.runtime.extensions.repackaged</groupId>
                <artifactId>vidocq-runtime-h2-repackaged</artifactId>
                requires com.h2database;
                """, LegacyCoordinates.rewrite(pom));
        assertEquals(Map.of(
                        "io.vidocq.runtime.extensions.module.repackaged", "io.vidocq.runtime.extensions.repackaged",
                        "vidocq-runtime-h2-module-repackaged", "vidocq-runtime-h2-repackaged"),
                LegacyCoordinates.renames(pom));
        String moved = LegacyCoordinates.rewrite(pom);
        assertEquals(moved, LegacyCoordinates.rewrite(moved));
        assertTrue(LegacyCoordinates.renames(moved).isEmpty());
    }

    @Test
    void theRuntimeAndTheConfigurationKeysStay() {
        String kept = "io.vidocq.runtime.core io.vidocq.runtime.extensions.microprofile.ravel"
                + " io.vidocq.cassini.client.maxEntitySize io.vidocq.vauban.weaver.startup";
        assertEquals(kept, LegacyCoordinates.rewrite(kept));
    }

    @Test
    void theNewNamesAreLeftAlone() {
        String moved = "io.vidocq.jakartaee.cassini io.vidocq.microprofile.ravel.api io.vidocq.transport.chappe"
                + " io.vidocq.runtime.extensions.jakartaee";
        assertEquals(moved, LegacyCoordinates.rewrite(moved));
        assertTrue(LegacyCoordinates.renames(moved).isEmpty());
    }

    @Test
    void theRenamesAreTheDistinctNamesOfZeroFiveTheTextHolds() {
        String pom = """
                <groupId>io.vidocq.runtime.extensions.jakartaee.core</groupId>
                <groupId>io.vidocq.runtime.extensions.jakartaee.core</groupId>
                requires io.vidocq.cassini.api;
                import io.vidocq.cassini.api.Rest;
                """;
        assertEquals(Map.of(
                        "io.vidocq.runtime.extensions.jakartaee.core", "io.vidocq.runtime.extensions.jakartaee",
                        "io.vidocq.cassini", "io.vidocq.jakartaee.cassini"),
                LegacyCoordinates.renames(pom));
    }
}

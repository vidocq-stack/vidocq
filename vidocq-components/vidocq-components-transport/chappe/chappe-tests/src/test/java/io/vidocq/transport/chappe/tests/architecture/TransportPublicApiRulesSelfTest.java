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
package io.vidocq.transport.chappe.tests.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.module.ModuleDescriptor;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Each check of {@link TransportPublicApiRules} catches what it forbids: fixtures of a descriptor and of a pom that
 * break it, and ones that keep it.
 */
class TransportPublicApiRulesSelfTest {

    @Test
    void anUnqualifiedExportIsCaught() {
        ModuleDescriptor open = ModuleDescriptor.newModule("fixture.open")
                .exports("fixture.open.api")
                .exports("fixture.open.seam", java.util.Set.of("fixture.reader"))
                .build();
        assertEquals(List.of("fixture.open.api"), TransportPublicApiRules.unqualifiedExports(open));

        ModuleDescriptor closed = ModuleDescriptor.newModule("fixture.closed")
                .exports("fixture.closed.seam", java.util.Set.of("fixture.reader"))
                .build();
        assertEquals(List.of(), TransportPublicApiRules.unqualifiedExports(closed));
    }

    @Test
    void anExportToAModuleOutsideChappeIsCaught() {
        ModuleDescriptor widened = ModuleDescriptor.newModule("fixture.widened")
                .exports(
                        "fixture.widened.seam",
                        java.util.Set.of("io.vidocq.transport.chappe.grpc", "io.vidocq.jakartaee.foy.core"))
                .build();
        assertEquals(
                List.of("fixture.widened.seam to io.vidocq.jakartaee.foy.core"),
                TransportPublicApiRules.exportTargetsOutsideChappe(widened));

        ModuleDescriptor kept = ModuleDescriptor.newModule("fixture.kept")
                .exports("fixture.kept.seam", java.util.Set.of("io.vidocq.transport.chappe.grpc"))
                .build();
        assertEquals(List.of(), TransportPublicApiRules.exportTargetsOutsideChappe(kept));
    }

    @Test
    void aJapicmpIncludeIsCaught() {
        String frozen = """
                <plugin><artifactId>japicmp-maven-plugin</artifactId>
                    <configuration><parameter><includes>
                        <include>io.vidocq.transport.chappe.http</include>
                        <include> io.vidocq.transport.chappe.http.h2 </include>
                    </includes></parameter></configuration>
                </plugin>
                """;
        assertEquals(
                List.of("io.vidocq.transport.chappe.http", "io.vidocq.transport.chappe.http.h2"),
                TransportPublicApiRules.japicmpIncludes(frozen));
        assertEquals(
                List.of(), TransportPublicApiRules.japicmpIncludes("<project><artifactId>x</artifactId></project>"));
    }

    @Test
    void aJapicmpReportTurnedOnIsCaught() {
        assertTrue(
                TransportPublicApiRules.japicmpEnabled("<properties><japicmp.skip>false</japicmp.skip></properties>"));
        assertFalse(
                TransportPublicApiRules.japicmpEnabled("<properties><japicmp.skip>true</japicmp.skip></properties>"));
        assertFalse(TransportPublicApiRules.japicmpEnabled("<project/>"));
    }
}

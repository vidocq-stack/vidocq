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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import io.vidocq.transport.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.Test;

/**
 * #685, decision Q11: chappe-http has no public API in 1.x. Its module descriptor exports nothing to the world and its
 * pom hands no package to japicmp (#288). A transport package that becomes public again is a decision to take, not an
 * accident: this test fails and names it.
 */
class TransportPublicApiTest {

    /** The module descriptor chappe-http ships, read from the class path entry of its classes. */
    private static ModuleDescriptor transport() throws URISyntaxException {
        Path location = Path.of(ConnectionInfo.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        return ModuleFinder.of(location).findAll().stream()
                .map(ModuleReference::descriptor)
                .filter(descriptor -> descriptor.name().equals("io.vidocq.transport.chappe.http"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no module descriptor of chappe-http in " + location));
    }

    @Test
    void theTransportDescriptorIsFound() throws URISyntaxException {
        assertTrue(
                transport().exports().stream()
                        .anyMatch(export -> export.source().equals("io.vidocq.transport.chappe.http")),
                "the descriptor of chappe-http is the one read");
    }

    @Test
    void theTransportExportsNothingToTheWorld() throws URISyntaxException {
        assertEquals(
                List.of(),
                TransportPublicApiRules.unqualifiedExports(transport()),
                "chappe-http has no public API in 1.x (#685, Q11): export these packages to Chappe's modules only");
    }

    @Test
    void theTransportExportsToChappeModulesOnly() throws URISyntaxException {
        assertEquals(
                List.of(),
                TransportPublicApiRules.exportTargetsOutsideChappe(transport()),
                "a transport package read by a module outside Chappe is a public API in practice (#685, Q11)");
    }

    @Test
    void theTransportExportsWhatChappeModulesNeed() throws URISyntaxException {
        // The packages and readers of Chappe's own main code; a reader that no longer needs a package is removed.
        assertEquals(
                Set.of(
                        "io.vidocq.transport.chappe.core",
                        "io.vidocq.transport.chappe.grpc",
                        "io.vidocq.transport.chappe.websocket"),
                readersOf("io.vidocq.transport.chappe.http"));
        assertEquals(
                Set.of(
                        "io.vidocq.transport.chappe.core",
                        "io.vidocq.transport.chappe.grpc",
                        "io.vidocq.transport.chappe.grpc.client"),
                readersOf("io.vidocq.transport.chappe.http.h2"));
        assertEquals(
                Set.of("io.vidocq.transport.chappe.grpc", "io.vidocq.transport.chappe.websocket"),
                readersOf("io.vidocq.transport.chappe.http.takeover"));
    }

    @Test
    void theTransportHandsNoPackageToJapicmp() throws IOException {
        String pom = Files.readString(Path.of("..", "chappe-http", "pom.xml"));
        assertEquals(
                List.of(),
                TransportPublicApiRules.japicmpIncludes(pom),
                "japicmp must not name a package of chappe-http: the transport freezes nothing in 1.x (#685, Q11)");
        assertTrue(
                !TransportPublicApiRules.japicmpEnabled(pom),
                "japicmp is off for chappe-http: without an include it would compare every public class");
    }

    private static Set<String> readersOf(String pkg) throws URISyntaxException {
        return transport().exports().stream()
                .filter(export -> export.source().equals(pkg))
                .flatMap(export -> export.targets().stream())
                .collect(Collectors.toSet());
    }
}

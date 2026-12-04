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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ConfigKeysTest {

    @Test
    void knownNamespacesAreRecognized() {
        assertTrue(ConfigKeys.isKnown("vidocq.http.port"));
        assertTrue(ConfigKeys.isKnown("vidocq.dev.debug"));
        assertTrue(ConfigKeys.isKnown("vidocq.pool.main.url"));
    }

    @Test
    void coreConsoleKeysAreRecognized() {
        // read by vidocq-runtime-core (console logging), so `vidocq doctor` must not flag them
        assertTrue(ConfigKeys.isKnown("vidocq.log.console"));
        assertTrue(ConfigKeys.isKnown("vidocq.console.color"));
    }

    @Test
    void coreBannerKeysAreRecognized() {
        // read by vidocq-runtime-core (startup banner)
        assertTrue(ConfigKeys.isKnown("vidocq.banner.mode"));
        assertTrue(ConfigKeys.isKnown("vidocq.banner.location"));
    }

    @Test
    void theLaunchModeKeyIsRecognized() {
        // read by vidocq-runtime-core (launch mode), so `vidocq doctor` must not flag it
        assertTrue(ConfigKeys.isKnown("vidocq.launch.mode"));
    }

    @Test
    void theStartupReportKeyIsRecognized() {
        // read by vidocq-runtime-core (startup report), so `vidocq doctor` must not flag it
        assertTrue(ConfigKeys.isKnown("vidocq.startup.report"));
        assertFalse(ConfigKeys.isKnown("vidocq.startpu.report"), "a typo in the namespace is still reported");
    }

    @Test
    void theHttpsKeysAreRecognized() {
        // read by the Chappe extension (the HTTPS listener, Vidocq/vidocq#872), so `vidocq doctor` must not flag them,
        // nor suggest vidocq.http.port for vidocq.https.port
        assertTrue(ConfigKeys.isKnown("vidocq.https.port"));
        assertTrue(ConfigKeys.isKnown("vidocq.tls.key-store"));
        // Vidocq/vidocq#877: the key alias, the protocols, the cipher suites, and the TLS keys of a named listener
        for (String key : new String[] {"vidocq.tls.key-alias", "vidocq.tls.protocols", "vidocq.tls.cipher-suites",
            "vidocq.chappe.listener.admin.tls.cert",
            // Vidocq/vidocq#880: HSTS, of the HTTPS listener and of a named one
            "vidocq.https.hsts.max-age", "vidocq.https.hsts.include-sub-domains", "vidocq.https.hsts.preload",
            "vidocq.chappe.listener.admin.hsts.max-age"}) {
            assertTrue(ConfigKeys.isKnown(key), key);
        }
        assertEquals(Optional.empty(), ConfigKeys.suggestion("vidocq.https.port"));
    }

    /**
     * BUG-20261204-75: {@code vidocq doctor} took {@code vidocq.naming.comp/env/jdbc/orders} for a typo. Every namespace
     * the extensions of the reactor describe is known.
     */
    @Test
    void everyDescribedNamespaceIsRecognized() throws IOException {
        assertTrue(ConfigKeys.isKnown("vidocq.naming.comp/env/jdbc/orders"));
        Set<String> unknown = new TreeSet<>();
        int described = 0;
        for (Path file : descriptionFiles()) {
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith(ConfigKeys.NAMESPACE_PREFIX)) {
                    described++;
                    String key = line.substring(0, line.indexOf('|'));
                    if (!ConfigKeys.isKnown(key)) {
                        unknown.add(key);
                    }
                }
            }
        }
        assertTrue(described > 0, "no key description read");
        assertEquals(Set.of(), unknown, "add their namespaces to ConfigKeys.KNOWN_NAMESPACES");
    }

    /** The key descriptions of the core and of the extensions, in the sources of the reactor. */
    private static List<Path> descriptionFiles() throws IOException {
        Path source = Path.of("src", "main", "resources", "META-INF", "vidocq", "config-user-keys.properties");
        List<Path> files = new ArrayList<>(List.of(Path.of("..", "vidocq-runtime-core").resolve(source)));
        try (Stream<Path> extensions = Files.walk(Path.of("..", "vidocq-runtime-extensions"), 2)) {
            extensions.map(module -> module.resolve(source)).filter(Files::isRegularFile).forEach(files::add);
        }
        return files;
    }

    @Test
    void unknownVidocqNamespacesAreRejected() {
        assertFalse(ConfigKeys.isKnown("vidocq.htpp.port"));
        assertFalse(ConfigKeys.isKnown("vidocq.bogus"));
        assertFalse(ConfigKeys.isKnown("vidocq.lanch.mode"), "a typo in the namespace is still reported");
    }

    @Test
    void nonVidocqKeysAreAlwaysAllowed() {
        assertTrue(ConfigKeys.isKnown("my.app.setting"));
        assertTrue(ConfigKeys.isKnown("logging.level"));
        assertTrue(ConfigKeys.isKnown("server"));
    }

    @Test
    void unknownKeysAreFilteredSortedAndDeduplicated() {
        List<String> unknown = ConfigKeys.unknownKeys(List.of(
                "vidocq.http.port",
                "vidocq.zzz",
                "vidocq.htpp.port",
                "vidocq.htpp.port",
                "my.app.setting"));

        assertEquals(List.of("vidocq.htpp.port", "vidocq.zzz"), unknown);
    }

    @Test
    void allKnownKeysYieldNoUnknowns() {
        assertTrue(ConfigKeys.unknownKeys(List.of(
                "vidocq.http.port", "vidocq.dev.debug", "app.name")).isEmpty());
    }

    /** Vidocq/vidocq#353: {@code vidocq config set} names the key the user most likely meant. */
    @Test
    void anUnknownNamespaceSuggestsTheClosestKnownOne() {
        assertEquals(Optional.of("vidocq.http.port"), ConfigKeys.suggestion("vidocq.htpp.port"));
        assertEquals(Optional.of("vidocq.launch.mode"), ConfigKeys.suggestion("vidocq.lanch.mode"));
        assertEquals(Optional.of("vidocq.profile"), ConfigKeys.suggestion("vidocq.profil"));
    }

    @Test
    void aKnownKeyOrAFarOneHasNoSuggestion() {
        assertEquals(Optional.empty(), ConfigKeys.suggestion("vidocq.http.port"));
        assertEquals(Optional.empty(), ConfigKeys.suggestion("vidocq.zzzzzzzz"));
        assertEquals(Optional.empty(), ConfigKeys.suggestion("my.app.setting"));
        assertEquals(Optional.empty(), ConfigKeys.suggestion("vidocq."));
    }
}

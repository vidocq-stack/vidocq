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
package io.vidocq.microprofile.ravel.internal;

import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("MicroprofilePropertiesConfigSource — built-in ord. 100 (MP Config 3.1 §3.4)")
class MicroprofilePropertiesConfigSourceTest {

    @Test
    void loadAll_returns_at_least_one_source_with_fixture_keys() {
        // §3.4 — META-INF/microprofile-config.properties est scanné depuis le ClassLoader.
        var sources = MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());

        assertNotNull(sources);
        assertFalse(sources.isEmpty(),
                "La fixture src/test/resources/META-INF/microprofile-config.properties doit être chargée");

        boolean found = false;
        for (var src : sources) {
            if ("hello-from-properties".equals(src.getValue("ravel.test.props.greeting"))) {
                found = true;
                break;
            }
        }
        assertTrue(found, "La fixture contient ravel.test.props.greeting=hello-from-properties");
    }

    @Test
    void ordinal_is_100() {
        var sources = MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());
        assertFalse(sources.isEmpty());
        for (var src : sources) {
            assertEquals(100, src.getOrdinal(),
                    "Toutes les MicroprofilePropertiesConfigSource ont ordinal 100");
        }
    }

    @Test
    void name_includes_url_for_diagnostics() {
        var sources = MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());
        for (var src : sources) {
            assertTrue(src.getName().startsWith("MicroprofilePropertiesConfigSource"),
                    "Nom canonique préfixé : " + src.getName());
        }
    }

    @Test
    void absent_key_returns_null() {
        var sources = MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());
        for (var src : sources) {
            assertNull(src.getValue("absent.key.no.match"));
        }
    }

    @Test
    void getPropertyNames_includes_fixture_keys() {
        var sources = MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());
        boolean foundKey = false;
        for (var src : sources) {
            if (src.getPropertyNames().contains("ravel.test.props.greeting")) {
                foundKey = true;
                break;
            }
        }
        assertTrue(foundKey);
    }

    @Test
    void implements_ConfigSource() {
        List<MicroprofilePropertiesConfigSource> sources =
                MicroprofilePropertiesConfigSource.loadAll(getClass().getClassLoader());
        for (var src : sources) {
            assertInstanceOf(ConfigSource.class, src);
        }
    }

    @Test
    void loadAll_with_classloader_without_resource_returns_empty_list() throws Exception {
        // ClassLoader vide : pas de fichier META-INF/microprofile-config.properties → liste vide.
        var emptyCl = new java.net.URLClassLoader(new java.net.URL[0], null);
        var sources = MicroprofilePropertiesConfigSource.loadAll(emptyCl);
        assertNotNull(sources);
        assertTrue(sources.isEmpty(), "Empty CL → no MP properties files");
        emptyCl.close();
    }

    /** BUG-20261209-141 (Vidocq/vidocq#1005): a file written in UTF-8 reads as written. */
    @Test
    void loadAll_reads_a_utf8_file_as_utf8() throws IOException {
        assertEquals(UTF8_VALUE, valueIn(("name=" + UTF8_VALUE + "\n").getBytes(StandardCharsets.UTF_8)));
    }

    /** A file written for the old rule, ISO-8859-1, keeps its meaning: it is not valid UTF-8. */
    @Test
    void loadAll_reads_a_file_that_is_not_utf8_as_iso_8859_1() throws IOException {
        assertEquals("Sébastien", valueIn("name=Sébastien\n".getBytes(StandardCharsets.ISO_8859_1)));
    }

    @Test
    void loadAll_still_reads_unicode_escapes() throws IOException {
        assertEquals("Sébastien", valueIn("name=S\\u00e9bastien\n".getBytes(StandardCharsets.US_ASCII)));
    }

    private static final String UTF8_VALUE = "Sébastien € 😀";

    @TempDir
    Path dir;

    private String valueIn(byte[] content) throws IOException {
        Path file = dir.resolve(MicroprofilePropertiesConfigSource.RESOURCE_PATH);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
        try (var loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
            List<MicroprofilePropertiesConfigSource> sources = MicroprofilePropertiesConfigSource.loadAll(loader);
            assertEquals(1, sources.size());
            return sources.getFirst().getValue("name");
        }
    }
}

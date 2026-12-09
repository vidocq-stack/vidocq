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
package io.vidocq.runtime.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PropertiesFileConfigSourceTest {

    @Test
    void ordinalIs100() {
        assertEquals(100, new PropertiesFileConfigSource().getOrdinal());
    }

    @Test
    void readsFromTestClasspathVidocqProperties() {
        PropertiesFileConfigSource src = new PropertiesFileConfigSource();
        assertEquals("from-vidocq", src.getValue("vidocq.test.file.key"));
    }

    @Test
    void readsFromApplicationProperties() {
        PropertiesFileConfigSource src = new PropertiesFileConfigSource();
        assertEquals("from-app", src.getValue("vidocq.test.app.key"));
    }

    /**
     * A key set in both files resolves to the {@code vidocq.properties} value, as it does with Ravel, where
     * {@code VidocqPropertiesConfigSource} (105) is above {@code ApplicationPropertiesConfigSource} (100)
     * (Vidocq/vidocq#829).
     */
    @Test
    void vidocqPropertiesWinsOverApplicationProperties() {
        assertEquals("from-vidocq", new PropertiesFileConfigSource().getValue("vidocq.test.both.key"));
    }

    @Test
    void returnsNullWhenKeyAbsent() {
        assertNull(new PropertiesFileConfigSource().getValue("totally.absent.key"));
    }

    @Test
    void propertyNamesExposesAllKeys() {
        PropertiesFileConfigSource src = new PropertiesFileConfigSource();
        assertTrue(src.getPropertyNames().contains("vidocq.test.file.key"));
        assertTrue(src.getPropertyNames().contains("vidocq.test.app.key"));
    }

    private static final String KEY = "greeting.name";
    private static final String UTF8_VALUE = "Sébastien € 😀";

    @TempDir
    Path dir;

    /** BUG-20261209-140 (Vidocq/vidocq#1005): both files are read as UTF-8, the encoding of the project. */
    @Test
    void vidocqPropertiesIsReadAsUtf8() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), KEY + "=" + UTF8_VALUE + "\n", StandardCharsets.UTF_8);
        assertEquals(UTF8_VALUE, valueOnClassPath());
    }

    @Test
    void applicationPropertiesIsReadAsUtf8() throws IOException {
        Files.writeString(dir.resolve("application.properties"), KEY + "=" + UTF8_VALUE + "\n",
                StandardCharsets.UTF_8);
        assertEquals(UTF8_VALUE, valueOnClassPath());
    }

    /** A file written for the old rule, in ISO-8859-1, is not valid UTF-8 and keeps its meaning. */
    @Test
    void aFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), KEY + "=Sébastien\n", StandardCharsets.ISO_8859_1);
        assertEquals("Sébastien", valueOnClassPath());
    }

    @Test
    void unicodeEscapesStillWork() throws IOException {
        Files.writeString(dir.resolve("vidocq.properties"), KEY + "=S\\u00e9bastien\n", StandardCharsets.US_ASCII);
        assertEquals("Sébastien", valueOnClassPath());
    }

    /** The value of {@link #KEY} the source reads with the files of {@link #dir} alone on the context loader. */
    private String valueOnClassPath() throws IOException {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
            thread.setContextClassLoader(loader);
            return new PropertiesFileConfigSource().getValue(KEY);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}

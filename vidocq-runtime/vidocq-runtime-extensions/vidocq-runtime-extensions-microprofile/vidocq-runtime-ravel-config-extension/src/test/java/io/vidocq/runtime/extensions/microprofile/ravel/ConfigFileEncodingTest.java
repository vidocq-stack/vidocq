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
package io.vidocq.runtime.extensions.microprofile.ravel;

import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * BUG-20261209-140 (Vidocq/vidocq#1005): the files of the application and the external file are read as UTF-8, and as
 * ISO-8859-1 when they are not valid UTF-8, as a {@code PropertyResourceBundle} reads them.
 */
class ConfigFileEncodingTest {

    private static final String KEY = "greeting.name";
    private static final String UTF8_VALUE = "Sébastien € 😀";
    private static final String LATIN1_VALUE = "Sébastien";

    @TempDir
    Path dir;

    @Test
    void vidocqPropertiesIsReadAsUtf8() throws IOException {
        assertEquals(UTF8_VALUE, onClassPath("vidocq.properties", utf8(), VidocqPropertiesConfigSource::new));
    }

    @Test
    void vidocqPropertiesThatIsNotUtf8IsReadAsIso88591() throws IOException {
        assertEquals(LATIN1_VALUE, onClassPath("vidocq.properties", latin1(), VidocqPropertiesConfigSource::new));
    }

    @Test
    void applicationPropertiesIsReadAsUtf8() throws IOException {
        assertEquals(UTF8_VALUE,
                onClassPath("application.properties", utf8(), ApplicationPropertiesConfigSource::new));
    }

    @Test
    void applicationPropertiesThatIsNotUtf8IsReadAsIso88591() throws IOException {
        assertEquals(LATIN1_VALUE,
                onClassPath("application.properties", latin1(), ApplicationPropertiesConfigSource::new));
    }

    @Test
    void theExternalFileIsReadAsUtf8() throws IOException {
        Path file = Files.write(dir.resolve("vidocq.properties"), utf8());
        assertEquals(UTF8_VALUE, new ExternalFileConfigSource(file).getValue(KEY));
    }

    @Test
    void theExternalFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Path file = Files.write(dir.resolve("vidocq.properties"), latin1());
        assertEquals(LATIN1_VALUE, new ExternalFileConfigSource(file).getValue(KEY));
    }

    @Test
    void unicodeEscapesStillWork() throws IOException {
        byte[] escaped = (KEY + "=S\\u00e9bastien\n").getBytes(StandardCharsets.US_ASCII);
        assertEquals(LATIN1_VALUE, onClassPath("vidocq.properties", escaped, VidocqPropertiesConfigSource::new));
    }

    private static byte[] utf8() {
        return (KEY + "=" + UTF8_VALUE + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] latin1() {
        return (KEY + "=" + LATIN1_VALUE + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The value of {@link #KEY} the source reads when {@code name} holds {@code content} on its loader. */
    private String onClassPath(String name, byte[] content, Supplier<ConfigSource> source) throws IOException {
        Files.write(dir.resolve(name), content);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
            thread.setContextClassLoader(loader);
            return source.get().getValue(KEY);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}

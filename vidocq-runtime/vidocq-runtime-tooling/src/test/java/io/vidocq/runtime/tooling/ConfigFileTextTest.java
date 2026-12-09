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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** BUG-20261209-140 (Vidocq/vidocq#1005): the tools read {@code vidocq.properties} as the runtime reads it. */
class ConfigFileTextTest {

    @TempDir
    Path dir;

    @Test
    void aUtf8FileIsReadAsUtf8() throws IOException {
        Path file = Files.writeString(dir.resolve("vidocq.properties"), "a=Sébastien € 😀\n",
                StandardCharsets.UTF_8);
        assertEquals("a=Sébastien € 😀\n", ConfigFileText.read(file));
    }

    @Test
    void aFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Path file = Files.writeString(dir.resolve("vidocq.properties"), "a=Sébastien\n",
                StandardCharsets.ISO_8859_1);
        assertEquals("a=Sébastien\n", ConfigFileText.read(file));
    }

    @Test
    void aByteOrderMarkIsDroppedAndEscapesAreKept() throws IOException {
        Path file = Files.write(dir.resolve("vidocq.properties"),
                new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '=', '\\', 'u', '0', '0', 'e', '9'});
        assertEquals("a=\\u00e9", ConfigFileText.read(file));
    }

    @Test
    void anEmptyFileIsEmpty() throws IOException {
        assertEquals("", ConfigFileText.read(Files.write(dir.resolve("vidocq.properties"), new byte[0])));
    }

    /** {@code vidocq config set} rewrites the file in UTF-8: a file in ISO-8859-1 is read, then written as UTF-8. */
    @Test
    void aFileWrittenBackAsUtf8ReadsTheSame() throws IOException {
        Path file = Files.writeString(dir.resolve("vidocq.properties"), "a=Sébastien\n",
                StandardCharsets.ISO_8859_1);
        Files.writeString(file, PropertiesText.set(ConfigFileText.read(file), "b", "€"));
        String written = Files.readString(file, StandardCharsets.UTF_8);
        assertEquals("Sébastien", PropertiesText.get(written, "a").orElseThrow());
        assertEquals("€", PropertiesText.get(written, "b").orElseThrow());
        assertEquals(written, ConfigFileText.read(file));
    }
}

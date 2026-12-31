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
package io.vidocq.microprofile.ravel.spi;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** BUG-20261209-141 (Vidocq/vidocq#1005): a properties file is read as UTF-8, else as ISO-8859-1. */
class PropertiesFilesTest {

    private static final String UTF8_VALUE = "Sébastien € 😀";

    @Test
    void aUtf8FileIsReadAsUtf8() throws IOException {
        assertEquals(UTF8_VALUE, load(("name=" + UTF8_VALUE).getBytes(StandardCharsets.UTF_8)).getProperty("name"));
    }

    @Test
    void aFileThatIsNotUtf8IsReadAsIso88591() throws IOException {
        Properties read = load("name=Sébastien\nother=ÿ".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals("Sébastien", read.getProperty("name"));
        assertEquals("ÿ", read.getProperty("other"));
    }

    @Test
    void escapesAreUndoneInBothEncodings() throws IOException {
        assertEquals("Sébastien €",
                load("name=S\\u00e9bastien \\u20ac".getBytes(StandardCharsets.US_ASCII)).getProperty("name"));
        assertEquals("é€",
                load("name=é\\u20ac".getBytes(StandardCharsets.ISO_8859_1)).getProperty("name"));
    }

    @Test
    void aByteOrderMarkIsNotPartOfTheFirstKey() throws IOException {
        byte[] body = ("name=" + UTF8_VALUE).getBytes(StandardCharsets.UTF_8);
        byte[] marked = new byte[body.length + 3];
        marked[0] = (byte) 0xEF;
        marked[1] = (byte) 0xBB;
        marked[2] = (byte) 0xBF;
        System.arraycopy(body, 0, marked, 3, body.length);

        assertEquals(UTF8_VALUE, load(marked).getProperty("name"));
    }

    @Test
    void anEmptyOrShortFileIsRead() throws IOException {
        assertEquals(0, load(new byte[0]).size());
        assertEquals("", load(new byte[] {'a'}).getProperty("a"));
    }

    @Test
    void aMalformedEscapeIsRefusedAsByProperties() {
        byte[] malformed = "name=\\uZZZZ".getBytes(StandardCharsets.US_ASCII);
        assertThrows(IllegalArgumentException.class, () -> load(malformed));
    }

    @Test
    void theEntriesAreAddedToThoseAlreadyThere() throws IOException {
        Properties target = new Properties();
        target.setProperty("kept", "yes");
        PropertiesFiles.load(target, new ByteArrayInputStream("added=yes".getBytes(StandardCharsets.UTF_8)));
        assertEquals("yes", target.getProperty("kept"));
        assertEquals("yes", target.getProperty("added"));
    }

    private static Properties load(byte[] content) throws IOException {
        Properties properties = new Properties();
        PropertiesFiles.load(properties, new ByteArrayInputStream(content));
        return properties;
    }
}

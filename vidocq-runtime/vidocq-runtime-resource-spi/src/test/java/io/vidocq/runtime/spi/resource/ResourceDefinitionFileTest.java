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
package io.vidocq.runtime.spi.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ResourceDefinitionFileTest {

    private static List<ResourceDefinition> read(String text) throws IOException {
        return ResourceDefinitionFile.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.ISO_8859_1)));
    }

    @Test
    void writesSortedAsciiLines() {
        var definition = new ResourceDefinition("datasource", "java:app/a", "@X", Map.of("url", "u"), Map.of("k", "v"));
        assertEquals("""
                0.name=java\\u003aapp/a
                0.origin=\\u0040X
                0.property.k=v
                0.setting.url=u
                0.type=datasource
                end=1
                """, ResourceDefinitionFile.write(List.of(definition)));
    }

    @Test
    void readsBackWhatItWrote() throws IOException {
        var first = new ResourceDefinition("datasource", "java:app/a", "@X",
                Map.of("password", "é#=: \n\\"), Map.of("a.b=c", ""));
        var second = new ResourceDefinition("datasource", "java:app/b", "@Y", Map.of(), Map.of());
        assertEquals(List.of(first, second), read(ResourceDefinitionFile.write(List.of(second, first))));
    }

    @Test
    void onePathPerType() {
        assertEquals("META-INF/vidocq/resource-definitions/datasource.properties", ResourceDefinitionFile.path("datasource"));
        assertThrows(IllegalArgumentException.class, () -> ResourceDefinitionFile.path("../x"));
    }

    @Test
    void oneFileHoldsOneType() {
        List<ResourceDefinition> mixed = List.of(
                new ResourceDefinition("datasource", "java:app/a", "@X", Map.of(), Map.of()),
                new ResourceDefinition("executor", "java:app/b", "@X", Map.of(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ResourceDefinitionFile.write(mixed));
    }

    @Test
    void refusesAForeignFile() {
        assertThrows(IllegalArgumentException.class, () -> read("nodot=1\n"));
        assertThrows(IllegalArgumentException.class, () -> read("0.type=t\n0.name=java\\u003aa\nend=1\n"));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> read("0.type=t\n0.name=java\\u003aa\n0.origin=o\n0.other=s3cret\nend=1\n"));
        assertFalse(failure.getMessage().contains("s3cret"));
    }

    @Test
    void refusesEveryTruncation() {
        List<ResourceDefinition> definitions = IntStream.range(0, 12)
                .mapToObj(i -> new ResourceDefinition("datasource", "java:app/" + i, "@X",
                        Map.of("url", "é"), Map.of("k", "v")))
                .toList();
        String text = ResourceDefinitionFile.write(definitions);
        for (int cut = 0; cut < text.length() - 1; cut++) {
            String truncated = text.substring(0, cut);
            assertThrows(IllegalArgumentException.class, () -> read(truncated), truncated);
        }
    }

    @Test
    void writesOnlyTheEndForNoDefinition() {
        assertEquals("end=0\n", ResourceDefinitionFile.write(List.of()));
    }
}

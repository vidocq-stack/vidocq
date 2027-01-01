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
package io.vidocq.jakartaee.champollion.codegen.apt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.bind.JsonbException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A generated reader of a REST type does not take more than a bounded number of distinct elements with one hash code
 * into a {@code Set} (elements that hash by content and are not {@code Comparable} cost the square of the array).
 */
class RestBindingsSetCollisionTest {

    private static GeneratedBindings shop;

    @BeforeAll
    static void compile(@TempDir Path tmp) throws Exception {
        shop = GeneratedBindings.compile(tmp, Map.of(
                "shop.TagResource", """
                        package shop;
                        import jakarta.ws.rs.*;
                        @Path("/tags")
                        public class TagResource {
                            @POST public void add(Tagged tagged) { }
                        }
                        """,
                "shop.Tagged", """
                        package shop;
                        import java.util.Set;
                        public record Tagged(String name, Set<Tag> tags) {}
                        """,
                "shop.Tag", """
                        package shop;
                        public record Tag(String id) {
                            @Override public int hashCode() { return 7; }
                        }
                        """));
    }

    @AfterAll
    static void close() throws Exception {
        shop.close();
    }

    private static String tagged(int count) {
        return IntStream.range(0, count).mapToObj(i -> "{\"id\":\"t" + i + "\"}")
                .collect(Collectors.joining(",", "{\"name\":\"n\",\"tags\":[", "]}"));
    }

    @Test
    void theGeneratedReaderRefusesASetWhoseElementsShareOneHashCode() {
        assertTrue(shop.hasBinding("shop.Tagged"));
        String json = tagged(5_000);
        assertThrows(JsonbException.class, () -> shop.readStatic("shop.Tagged", json));
    }

    @Test
    void theGeneratedReaderStillReadsASetWithAFewCollisions() throws Exception {
        Object read = shop.readStatic("shop.Tagged", tagged(200));
        assertEquals(200, ((Set<?>) read.getClass().getMethod("tags").invoke(read)).size());
    }
}

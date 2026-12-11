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

import io.vidocq.runtime.spi.config.StartProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ravel replaces the native sources: the properties of a start reach it through a MicroProfile source. */
class StartPropertiesMpConfigSourceTest {

    @AfterEach
    void cleanup() {
        StartProperties.clear();
    }

    @Test
    void ravelSeesTheStartProperties() {
        StartProperties.set(Map.of("acme.k", "start"));
        StartPropertiesMpConfigSource source = new StartPropertiesMpConfigSource();

        assertEquals("start", source.getValue("acme.k"));
        assertEquals(Set.of("acme.k"), source.getPropertyNames());
        assertEquals(450, source.getOrdinal());
    }

    @Test
    void withoutAStartTheSourceIsEmpty() {
        assertNull(new StartPropertiesMpConfigSource().getValue("acme.k"));
    }

    @Test
    void theSourceIsListedForTheClassPath() throws IOException {
        try (InputStream in = getClass().getResourceAsStream(
                "/META-INF/services/org.eclipse.microprofile.config.spi.ConfigSource")) {
            String services = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(services.contains(StartPropertiesMpConfigSource.class.getName()), services);
        }
    }
}

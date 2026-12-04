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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A mistyped key of a pool is named at start, with the key it looks like (BUG-20261204-54). */
class PoolKeysTest {

    @Test
    void aKeyOfTheWrongCaseIsNamedWithTheRightOne() {
        assertEquals(List.of("vidocq.pool.maxsize is ignored: no such setting of a pool. Did you mean "
                        + "vidocq.pool.maxSize?"),
                PoolKeys.ignored(List.of("vidocq.pool.url", "vidocq.pool.maxsize")));
    }

    @Test
    void theNameOfANamedPoolIsKept() {
        assertEquals(List.of("vidocq.pool.audit.min-idle is ignored: no such setting of a pool. Did you mean "
                        + "vidocq.pool.audit.minIdle?"),
                PoolKeys.ignored(List.of("vidocq.pool.audit.url", "vidocq.pool.audit.min-idle")));
    }

    @Test
    void aKeyThatLooksLikeNoneIsNamedWithTheSettingsOfAPool() {
        String ignored = PoolKeys.ignored(List.of("vidocq.pool.size")).getFirst();

        assertTrue(ignored.startsWith("vidocq.pool.size is ignored: no such setting of a pool. A pool has "), ignored);
        assertTrue(ignored.contains("maxLifetime, maxSize, minIdle, "), ignored);
        assertTrue(ignored.endsWith(", after vidocq.pool. or vidocq.pool.<name>."), ignored);
    }

    /** The name of a datasource is one segment, so a dot in it makes a key no pool reads. */
    @Test
    void aNameWithADotIsNotOneOfAPool() {
        assertEquals(1, PoolKeys.ignored(List.of("vidocq.pool.a.b.url")).size());
    }

    @Test
    void theKeysOfAPoolAndThoseOfOthersAreNotNamed() {
        assertEquals(List.of(), PoolKeys.ignored(List.of("vidocq.pool.url", "vidocq.pool.audit.maxSize",
                "vidocq.poolside.x", "VIDOCQ_POOL_MAXSIZE", "vidocq.dev.provided.vidocq.pool.url", "maxsize")));
    }

    /** The settings are those the description file of the extension gives to vidocq doctor and to the IDEs. */
    @Test
    void theSettingsAreTheDescribedOnes() throws IOException {
        var descriptions = new Properties();
        try (var in = PoolKeys.class.getResourceAsStream("/META-INF/vidocq/config-user-keys.properties")) {
            assertNotNull(in);
            descriptions.load(in);
        }
        String prefix = "vidocq.pool.[<datasource>].";
        Set<String> described = descriptions.stringPropertyNames().stream().filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length(), line.indexOf('|'))).collect(Collectors.toSet());

        assertEquals(described, Set.copyOf(PoolKeys.SETTINGS));
    }
}

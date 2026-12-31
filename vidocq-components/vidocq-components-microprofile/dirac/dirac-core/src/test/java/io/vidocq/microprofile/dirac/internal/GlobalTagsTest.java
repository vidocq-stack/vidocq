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
package io.vidocq.microprofile.dirac.internal;

import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MicroProfile Metrics 5.1, "Tags": {@code mp.metrics.tags}. */
class GlobalTagsTest {
    private static final String KEY = "mp.metrics.tags";

    @AfterEach
    void clearProperty() {
        System.clearProperty(KEY);
    }

    @Test
    void noGlobalTagWithoutTheKey() {
        assertEquals(Map.of(), exported());
        System.setProperty(KEY, " ");
        assertEquals(Map.of(), exported());
    }

    /** The example of the specification: an equal sign and a comma of a value are escaped. */
    @Test
    void readsTheTagsAndUnescapesTheirValues() {
        System.setProperty(KEY, "app=shop,tier=integration,special=deli\\=ver\\,y");

        assertEquals(Map.of("app", "shop", "tier", "integration", "special", "deli=ver,y"), exported());
    }

    @Test
    void theLastOccurrenceOfATagIsUsedAndTheTagOfTheMetricWins() {
        System.setProperty(KEY, "app=shop, app=store, tier=integration");

        assertEquals(Map.of("app", "store", "tier", "unit"), exported(new Tag("tier", "unit")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"app", "=shop", "my-app=shop", "app=shop,,tier=it", "mp_scope=base", "mp_app=shop"})
    void anInvalidTagIsRejectedWithTheNameOfTheKey(String value) {
        System.setProperty(KEY, value);

        var failure = assertThrows(IllegalArgumentException.class, GlobalTags::check);

        assertTrue(failure.getMessage().startsWith(KEY + ": "), failure.getMessage());
    }

    private static Map<String, String> exported(Tag... tags) {
        return GlobalTags.configured().exportedWith(new MetricID("hits", tags));
    }
}

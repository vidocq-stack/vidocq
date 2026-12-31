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
package io.vidocq.transport.chappe.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.Optional;

import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.MountSettings;

import org.junit.jupiter.api.Test;

/** A mount of type static, which MountSettings.staticFiles() built before. */
class StaticFileHandlerMountTest {

    @Test
    void aStaticMountNeedsOneOfItsTwoRoots() {
        MountSettings neither = MountSettings.of(prefixed(Map.of("vidocq.http.mount.ui.path", "/")), "ui");
        assertEquals(
                "Mount 'ui' (type=static) requires either vidocq.http.mount.ui.classpath or .filesystem",
                assertThrows(IllegalStateException.class, () -> StaticFileHandler.of(neither))
                        .getMessage());

        MountSettings both = MountSettings.of(
                ChappeSettings.of(Map.of("http.mount.ui.classpath", "static", "http.mount.ui.filesystem", "/var/www")),
                "ui");
        assertEquals(
                "Mount 'ui' declares both classpath and filesystem — pick one.",
                assertThrows(IllegalStateException.class, () -> StaticFileHandler.of(both))
                        .getMessage());
    }

    /** Settings written under {@code vidocq.}, as the runtime names them. */
    private static ChappeSettings prefixed(Map<String, String> data) {
        return new ChappeSettings() {
            @Override
            public Optional<String> value(String key) {
                return Optional.ofNullable(data.get("vidocq." + key));
            }

            @Override
            public String name(String key) {
                return "vidocq." + key;
            }

            @Override
            public java.util.Set<String> keys() {
                java.util.Set<String> keys = new java.util.LinkedHashSet<>();
                for (String k : data.keySet()) keys.add(k.substring("vidocq.".length()));
                return keys;
            }
        };
    }
}

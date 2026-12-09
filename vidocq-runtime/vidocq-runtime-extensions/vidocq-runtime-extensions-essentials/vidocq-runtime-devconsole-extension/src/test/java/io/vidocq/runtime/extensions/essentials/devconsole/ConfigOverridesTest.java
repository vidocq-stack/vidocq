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
package io.vidocq.runtime.extensions.essentials.devconsole;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The overrides of the {@code config} panel: system properties set from the console, each remembering what the
 * property held before the first one, so that a reset puts the launch back.
 */
class ConfigOverridesTest {

    private final Properties properties = new Properties();
    private final ConfigOverrides overrides = new ConfigOverrides(() -> properties);

    @Test
    void anOverrideSetsTheSystemProperty() {
        overrides.set("greeting.message", "Hi");

        assertEquals("Hi", properties.getProperty("greeting.message"));
        assertEquals("Hi", overrides.current("greeting.message"));
        assertTrue(overrides.contains("greeting.message"));
        assertEquals(List.of("greeting.message"), overrides.keys());
    }

    @Test
    void aResetOfAKeyTheLaunchDidNotSetClearsIt() {
        overrides.set("greeting.message", "Hi");

        assertTrue(overrides.reset("greeting.message"));

        assertNull(properties.getProperty("greeting.message"));
        assertFalse(overrides.contains("greeting.message"));
        assertEquals(List.of(), overrides.keys());
    }

    @Test
    void aResetPutsBackTheValueTheLaunchGaveEvenAfterSeveralOverrides() {
        properties.setProperty("vidocq.http.port", "8081");
        overrides.set("vidocq.http.port", "9090");
        overrides.set("vidocq.http.port", "9091");

        assertEquals("9091", properties.getProperty("vidocq.http.port"));
        assertTrue(overrides.reset("vidocq.http.port"));

        assertEquals("8081", properties.getProperty("vidocq.http.port"), "the launch -D, not the first override");
    }

    @Test
    void aResetOfAKeyNotOverriddenChangesNothing() {
        properties.setProperty("vidocq.http.port", "8081");

        assertFalse(overrides.reset("vidocq.http.port"));

        assertEquals("8081", properties.getProperty("vidocq.http.port"));
    }

    @Test
    void theKeysAreSorted() {
        overrides.set("b.key", "1");
        overrides.set("a.key", "2");

        assertEquals(List.of("a.key", "b.key"), overrides.keys());
    }

    /** The overrides of the JVM are its system properties, which every configuration source of a boot reads. */
    @Test
    void theJvmsOverridesAreItsSystemProperties() {
        String key = "vidocq.devconsole.test.override." + System.nanoTime();
        try {
            ConfigOverrides.JVM.set(key, "on");
            assertEquals("on", System.getProperty(key));
            assertTrue(ConfigOverrides.JVM.reset(key));
            assertNull(System.getProperty(key));
            assertFalse(ConfigOverrides.JVM.contains(key));
        } finally {
            System.clearProperty(key);
        }
    }
}

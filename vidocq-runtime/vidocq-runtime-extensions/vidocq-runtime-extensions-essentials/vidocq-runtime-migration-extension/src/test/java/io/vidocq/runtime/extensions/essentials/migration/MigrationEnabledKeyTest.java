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
package io.vidocq.runtime.extensions.essentials.migration;

import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq.migration.enabled}, read with the rules of MicroProfile Config, where an empty value is no value. Its
 * default runs the migrations, which cannot be undone: the one key that refuses to be set and empty
 * (Vidocq/vidocq#925).
 *
 * <p>No backend is on the path of these tests: a migration that is enabled stops at the choice of one, a disabled one
 * never gets there.</p>
 */
class MigrationEnabledKeyTest {

    private static final String ENABLED = "vidocq.migration.enabled";
    private static final String REFUSAL = "vidocq.migration.enabled is set and has no value: say true or false."
            + " An empty value would leave the default, which runs the migrations";

    @Test
    void anEmptyValueStopsTheStartInsteadOfRunningTheMigrations() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of(ENABLED, "", "vidocq.pool.url", "jdbc:h2:mem:x"));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> extension.configure(config));

        assertEquals(REFUSAL, refused.getMessage());
    }

    @Test
    void anEmptyValueOfTheActiveProfileStopsTheStartToo() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of("vidocq.profile", "prod", "%prod." + ENABLED, "",
                "vidocq.pool.url", "jdbc:h2:mem:x"));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> extension.configure(config));

        assertEquals(REFUSAL, refused.getMessage());
    }

    @Test
    void anExpressionThatGivesNoValueStopsTheStartToo() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of(ENABLED, "${MIGRATE_AT_START_OF_NO_ONE}",
                "vidocq.pool.url", "jdbc:h2:mem:x"));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> extension.configure(config));

        assertEquals(REFUSAL, refused.getMessage());
    }

    /** {@code yes}, {@code on}, {@code 1} and {@code y} are true, as the description of the key says. */
    @Test
    void aWordMicroProfileConfigReadsAsTrueEnablesTheMigrations() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of(ENABLED, "yes", "vidocq.pool.url", "jdbc:h2:mem:x"));

        IllegalStateException enabled = assertThrows(IllegalStateException.class, () -> extension.configure(config));

        assertTrue(enabled.getMessage().contains("no SchemaMigrator"), enabled.getMessage());
    }

    @Test
    void anyOtherWordDisablesThem() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of(ENABLED, "off", "vidocq.pool.url", "jdbc:h2:mem:x"));

        assertDoesNotThrow(() -> extension.configure(config));
    }

    @Test
    void aKeyThatIsNotSetLeavesThemEnabled() {
        MigrationExtension extension = new MigrationExtension(List::of);
        VidocqConfig config = config(Map.of("vidocq.pool.url", "jdbc:h2:mem:x"));

        IllegalStateException enabled = assertThrows(IllegalStateException.class, () -> extension.configure(config));

        assertTrue(enabled.getMessage().contains("no SchemaMigrator"), enabled.getMessage());
    }

    private static VidocqConfig config(Map<String, String> values) {
        return new VidocqConfigImpl(List.of(new MapSource(values)));
    }

    private record MapSource(Map<String, String> values) implements ConfigSource {

        @Override
        public String getName() {
            return "file";
        }

        @Override
        public int getOrdinal() {
            return 100;
        }

        @Override
        public String getValue(String key) {
            return values.get(key);
        }

        @Override
        public Set<String> getPropertyNames() {
            return values.keySet();
        }
    }
}

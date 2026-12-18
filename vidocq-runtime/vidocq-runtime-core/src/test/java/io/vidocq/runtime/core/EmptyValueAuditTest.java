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
package io.vidocq.runtime.core;

import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.ConfigSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MicroProfile Config reads a key that is set and empty as a key that is not set: its default applies, and the value
 * of a source below is erased. Nothing says so, and a setting can flip that way ({@code VIDOCQ_MIGRATION_ENABLED=} left
 * empty by a compose file), so the boot reports each such key the runtime read (Vidocq/vidocq#925).
 */
class EmptyValueAuditTest {

    private static final String URL = "vidocq.pool.orders.url";

    @Test
    void aKeyReadWhileSetAndEmptyIsReportedWithItsSource() {
        VidocqConfigImpl config = config(new MapSource("file", 100, Map.of(URL, "")));

        assertEquals(Optional.empty(), config.getValue(URL));

        assertEquals(List.of("[VIDOCQ-CFG-004] Configuration key 'vidocq.pool.orders.url' is set and empty in file:"
                + " it is read as not set, so its default applies"), audit(config));
    }

    @Test
    void anEmptyValueThatErasesTheOneOfASourceBelowIsReportedWithTheSourceThatErases() {
        VidocqConfigImpl config = config(new MapSource("environment", 300, Map.of(URL, "")),
                new MapSource("file", 100, Map.of(URL, "jdbc:h2:mem:orders")));

        assertEquals(Optional.empty(), config.getValue(URL, String.class));

        assertEquals(List.of("[VIDOCQ-CFG-004] Configuration key 'vidocq.pool.orders.url' is set and empty in"
                + " environment: it is read as not set, so its default applies"), audit(config));
    }

    @Test
    void aKeyReadSeveralTimesIsReportedOnce() {
        VidocqConfigImpl config = config(new MapSource("file", 100, Map.of(URL, "")));

        config.getValue(URL);
        config.getValue(URL, Integer.class);
        config.getValues(URL, String.class);

        assertEquals(1, audit(config).size());
    }

    @Test
    void anEmptyKeyNothingReadAKeyWithAValueAndAKeyOfTheApplicationAreNotReported() {
        VidocqConfigImpl config = config(new MapSource("file", 100,
                Map.of(URL, "", "vidocq.pool.audit.url", "jdbc:h2:mem:audit", "greeting", "")));

        config.getValue("vidocq.pool.audit.url");
        config.getValue("greeting");

        assertEquals(List.of(), audit(config));
    }

    /** The boot alone is watched, as for the keys nothing reads. */
    @Test
    void aKeyReadAfterTheAuditIsNotRecorded() {
        VidocqConfigImpl config = config(new MapSource("file", 100, Map.of(URL, "")));
        audit(config);

        config.getValue(URL);

        assertEquals(Map.of(), config.emptyValuesRead());
    }

    private static List<String> audit(VidocqConfigImpl config) {
        VidocqExtension pool = new VidocqExtension() {
            @Override
            public String name() {
                return "pool";
            }

            @Override
            public Set<String> configKeys() {
                return Set.of("vidocq.pool.*");
            }
        };
        List<String> anomalies = new ArrayList<>();
        VidocqBootstrap.auditConfigKeys(config, List.of(pool),
                (code, message) -> anomalies.add("[" + code + "] " + message));
        return anomalies;
    }

    private static VidocqConfigImpl config(ConfigSource... sources) {
        return new VidocqConfigImpl(List.of(sources));
    }

    private record MapSource(String name, int ordinal, Map<String, String> values) implements ConfigSource {

        @Override
        public String getName() {
            return name;
        }

        @Override
        public int getOrdinal() {
            return ordinal;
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

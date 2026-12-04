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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A key that holds a free name is found by its own name, which an environment variable does not keep: what only a
 * variable declares is reported (BUG-20261205-26).
 */
class EnvironmentVariableAuditTest {

    private static final String POOL_URL = "VIDOCQ_POOL_ORDERS_URL";

    private static final String POOL_URL_UNREAD = "[VIDOCQ-CFG-003] Environment variable 'VIDOCQ_POOL_ORDERS_URL' is"
            + " read by nothing and has no effect: a variable does not keep the name that vidocq.pool.<datasource>.url"
            + " holds. Write vidocq.pool.orders.url=${VIDOCQ_POOL_ORDERS_URL} in vidocq.properties, with the name in"
            + " its own case";

    @TempDir
    private Path extensionJar;

    private final ClassLoader before = Thread.currentThread().getContextClassLoader();

    private URLClassLoader loader;

    @BeforeEach
    void anExtensionDescribesItsKeys() throws IOException {
        Path file = extensionJar.resolve("META-INF/vidocq/config-user-keys.properties");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                # comment about vidocq.pool.<none>.x|
                vidocq.pool.[<datasource>].url|doc=The JDBC URL.
                vidocq.pool.[<datasource>].url|type=string
                vidocq.pool.[<datasource>].password|secret=true
                vidocq.http.mount.<mount>.control|doc=Not a key: the end of another one.
                vidocq.http.mount.<mount>.cache-control|doc=The header.
                vidocq.persistence.<unit>.properties.*|doc=Whatever the provider takes.
                vidocq.dev.postgres.[<datasource>].port|doc=Read by the tools.
                """);
        loader = new URLClassLoader(new URL[] {extensionJar.toUri().toURL()}, before);
        Thread.currentThread().setContextClassLoader(loader);
    }

    @AfterEach
    void close() throws IOException {
        Thread.currentThread().setContextClassLoader(before);
        loader.close();
    }

    @Test
    void aVariableWhoseNameNoKeyTellsIsReportedWithoutItsValue() {
        assertEquals(List.of(POOL_URL_UNREAD), audit(config(Map.of(POOL_URL, "jdbc:secret"))));
    }

    @Test
    void theLongestKeyIsTheOneMeant() {
        assertEquals(List.of("vidocq.http.mount.site.cache-control=${VIDOCQ_HTTP_MOUNT_SITE_CACHE_CONTROL}"),
                audit(config(Map.of("VIDOCQ_HTTP_MOUNT_SITE_CACHE_CONTROL", "no-store"))).stream()
                        .map(text -> text.substring(text.indexOf("Write ") + 6, text.indexOf(" in vidocq.properties")))
                        .toList());
    }

    /** Another key gives the name, so the runtime asks for the variable, or has no use for it: not what is reported. */
    @Test
    void aVariableOfANameAKeyTellsIsNotReported() {
        assertEquals(List.of(), audit(config(Map.of("vidocq.pool.orders.url", "jdbc:h2:mem:orders",
                "VIDOCQ_POOL_ORDERS_PASSWORD", "secret"))));
        assertEquals(List.of(), audit(config(Map.of("vidocq.pool.orders.url", "${VIDOCQ_POOL_ORDERS_URL}",
                POOL_URL, "jdbc:h2:mem:orders"))));
    }

    /** The name may be written in the code: an extension that asks for its keys finds the variable. */
    @Test
    void aVariableSomethingAskedForIsNotReported() {
        VidocqConfigImpl asked = config(Map.of(POOL_URL, "jdbc:h2:mem:orders"));
        asked.getValue("vidocq.pool.orders.url");

        assertEquals(List.of(), audit(asked));
    }

    @Test
    void aVariableOfAnotherKeyIsNotReported() {
        assertEquals(List.of(), audit(config(Map.of("VIDOCQ_POOL_URL", "a", "VIDOCQ_POOL__URL", "b",
                "VIDOCQ_DEV_POSTGRES_ORDERS_PORT", "5432", "VIDOCQ_PERSISTENCE_SHOP_PROPERTIES_X", "c",
                "VIDOCQ_HOME", "d", "POOL_ORDERS_URL", "e"))));
    }

    /** The boot alone is watched: a lookup made later costs nothing more. */
    @Test
    void theKeysAskedForAreRecordedUntilTheAudit() {
        VidocqConfigImpl config = config(Map.of());
        config.getValue("vidocq.pool.orders.url");
        config.getValue("greeting");

        assertEquals(Set.of("vidocq.pool.orders.url"), config.endRecordOfLookups());

        config.getValue("vidocq.pool.audit.url");
        assertEquals(Set.of(), config.endRecordOfLookups());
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

    /** {@code values}, as two sources hold them: the environment, whose variables answer for a key, and a file. */
    private static VidocqConfigImpl config(Map<String, String> values) {
        Map<String, String> variables = values.entrySet().stream()
                .filter(entry -> !entry.getKey().startsWith("vidocq."))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        Map<String, String> file = values.entrySet().stream().filter(entry -> entry.getKey().startsWith("vidocq."))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return new VidocqConfigImpl(Stream.of(variables, file).<ConfigSource>map(MapSource::new).toList());
    }

    private record MapSource(Map<String, String> values) implements ConfigSource {

        @Override
        public String getName() {
            return "map";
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

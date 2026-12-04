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
package io.vidocq.runtime.extensions.microprofile.grimm.openapi;

import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link GrimmOpenApiExtension}: which mounts serve the REST resources, and the one path they are under. */
class GrimmOpenApiExtensionTest {

    private static final String API = "vidocq.http.mount.api";
    private static final String REST = "vidocq.rest";

    @Test
    void theAutomaticMountAndTheDeclaredRestfulOnesMayServeTheResources() {
        VidocqConfig config = new MapConfig(Map.of(
                API + ".type", "restful", API + ".path", "/api",
                "vidocq.http.mount.ui.type", "static", "vidocq.http.mount.ui.path", "/"));

        assertEquals(List.of(REST, API), GrimmOpenApiExtension.restMounts(config));
        assertEquals(List.of(REST), GrimmOpenApiExtension.restMounts(new MapConfig(Map.of())));
    }

    @Test
    void thePathIsTheOneOfTheOnlyRestMount() {
        assertEquals(Optional.of("/v2"), restPath(Map.of(REST, "/v2")));
        assertEquals(Optional.of("/api"), restPath(Map.of(API, "/api")));
    }

    /** Resources served as a Servlet have no mount, and two paths are not one: the document keeps the declared path. */
    @Test
    void noMountOrSeveralPathsGiveNoPath() {
        assertEquals(Optional.empty(), restPath(Map.of()));
        assertEquals(Optional.empty(), restPath(Map.of(REST, "/v2", API, "/api")));
    }

    private static Optional<String> restPath(Map<String, String> served) {
        return GrimmOpenApiExtension.restPath(List.of(REST, API), owner -> Optional.ofNullable(served.get(owner)));
    }

    /** A configuration read from a map. */
    private record MapConfig(Map<String, String> values) implements VidocqConfig {

        @Override
        public Optional<String> getValue(String key) {
            return Optional.ofNullable(values.get(key));
        }

        @Override
        public <T> Optional<T> getValue(String key, Class<T> type) {
            return getValue(key).map(type::cast);
        }

        @Override
        public <T> List<T> getValues(String key, Class<T> elementType) {
            return getValue(key, elementType).stream().toList();
        }

        @Override
        public Iterable<String> getPropertyNames() {
            return new TreeMap<>(values).keySet();
        }

        @Override
        public Iterable<ConfigSource> getConfigSources() {
            return List.of();
        }
    }
}

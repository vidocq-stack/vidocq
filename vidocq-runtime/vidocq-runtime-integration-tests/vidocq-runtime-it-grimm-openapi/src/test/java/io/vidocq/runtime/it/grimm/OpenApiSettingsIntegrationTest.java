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
package io.vidocq.runtime.it.grimm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The configuration of an application whose resources are described at compilation: the document follows the keys
 * read at start.
 */
class OpenApiSettingsIntegrationTest {

    /** BUG-20261205-40: the fragment stayed in the document whatever the scan keys said. */
    @ParameterizedTest
    @ValueSource(strings = {
        "mp.openapi.scan.disable=true",
        "mp.openapi.scan.exclude.packages=io.vidocq.runtime.it",
        "mp.openapi.scan.exclude.classes=io.vidocq.runtime.it.grimm.GreetingResource"
    })
    void aResourceTheScanKeysHideIsServedAndNotDocumented(String configuration) throws Exception {
        try (DeployedApp app = new DeployedApp(configuration)) {
            assertEquals("hello-vidocq", app.get("/api/greet").body());
            assertFalse(app.document().contains("greet"), app.document());
        }
    }

    @Test
    void theApplicationPathIsInThePaths() throws Exception {
        try (DeployedApp app = new DeployedApp("")) {
            assertEquals("hello-vidocq", app.get("/api/greet").body());
            assertTrue(app.document().contains("\"/api/greet\""), app.document());
            assertFalse(app.document().contains("\"servers\""), app.document());
        }
    }

    /**
     * MicroProfile OpenAPI 4.1 §5.4: a server and a path resolve to the URL the resource answers on
     * (BUG-20261205-41). {@code vidocq.rest.context-path} replaces the {@code @ApplicationPath}.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "vidocq.rest.context-path=/v2",
        "vidocq.http.mount.rest.type=restful\nvidocq.http.mount.rest.path=/v2"
    })
    void theDocumentFollowsTheRestMount(String configuration) throws Exception {
        try (DeployedApp app = new DeployedApp(configuration)) {
            assertEquals("hello-vidocq", app.get("/v2/greet").body());
            String document = app.document();
            assertFalse(document.contains("/api"), document);
            assertTrue(document.contains("\"/greet\""), document);
            assertTrue(document.contains("\"/v2\""), document);
        }
    }
}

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
package io.vidocq.microprofile.knock.it.quarkus;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Knock's jars, unchanged and with nothing to configure, in a Quarkus application. */
@QuarkusTest
class QuarkusPortabilityTest {

    @TestHTTPResource("/")
    URI application;

    /**
     * MicroProfile Health 4.0, "Different kinds of Health Checks": each procedure is called for its own kind. ArC did not
     * know the three qualifiers, whose archive had no index, so every check was in the three probes (BUG-20261205-44).
     */
    @ParameterizedTest
    @CsvSource({"health/live, live", "health/ready, ready", "health/started, started", "health, live ready started"})
    void eachCheckIsReportedUnderItsOwnProbe(String path, String checks) throws IOException {
        try (InputStream body = application.resolve(path).toURL().openStream();
                JsonReader reader = Json.createReader(body)) {
            List<String> names = reader.readObject().getJsonArray("checks").getValuesAs(JsonObject.class).stream()
                    .map(check -> check.getString("name"))
                    .toList();

            assertEquals(List.of(checks.split(" ")), names);
        }
    }
}

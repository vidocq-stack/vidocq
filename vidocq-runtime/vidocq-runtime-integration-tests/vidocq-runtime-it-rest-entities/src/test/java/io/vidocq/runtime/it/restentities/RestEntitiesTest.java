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
package io.vidocq.runtime.it.restentities;

import io.vidocq.runtime.junit.VidocqApplication;
import io.vidocq.runtime.junit.VidocqResponse;
import io.vidocq.runtime.junit.VidocqTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity a resource returns and accepts works under Java modules with no {@code opens} (Vidocq/vidocq#684): the
 * application's module opens and exports nothing, and JSON-B maps its entities through the bindings generated at build
 * time. A package JSON-B had to reach by reflection would fail the request with the line to add.
 */
@VidocqTest
class RestEntitiesTest {

    private static final String JSON = "application/json";

    @Test
    void theApplicationModuleOpensAndExportsNothing() {
        Module module = Book.class.getModule();

        assertTrue(module.isNamed(), "the application runs as a named module");
        assertTrue(module.getDescriptor().opens().isEmpty(), () -> "opens: " + module.getDescriptor().opens());
        assertTrue(module.getDescriptor().exports().isEmpty(), () -> "exports: " + module.getDescriptor().exports());
    }

    @Test
    void theEntitiesHaveAGeneratedBinding() throws Exception {
        for (Class<?> entity : new Class<?>[] {Book.class, Note.class, Visit.class}) {
            assertNotNull(Class.forName(entity.getName() + "$$Binding", false, entity.getClassLoader()), entity.getName());
        }
    }

    @Test
    void anEntityIsAcceptedAndReturnedAsItIs(VidocqApplication application) {
        VidocqResponse created = application.post("/api/books", JSON,
                "{\"title\":\"Les Miserables\",\"price\":12.50,\"published\":\"1862-04-03\"}");

        assertEquals(200, created.status(), () -> created.body() + application.log());
        assertTrue(created.body().contains("\"title\":\"Les Miserables\""), created.body());
        assertTrue(created.body().contains("\"published\":\"1862-04-03\""), created.body());
        assertTrue(created.body().contains("\"id\":"), "the generated id comes back: " + created.body());

        VidocqResponse list = application.get("/api/books");
        assertEquals(200, list.status(), () -> list.body() + application.log());
        assertTrue(list.body().startsWith("[") && list.body().contains("Les Miserables"), list.body());
    }

    @Test
    void anEntityInAResponseIsWrittenAsItIs(VidocqApplication application) {
        VidocqResponse created = application.post("/api/books", JSON, "{\"title\":\"Candide\",\"price\":7.00}");
        assertEquals(200, created.status(), created.body());
        String id = created.body().replaceAll("(?s).*\"id\":(\\d+).*", "$1");

        VidocqResponse one = application.get("/api/books/" + id);
        VidocqResponse inAResponse = application.get("/api/books/" + id + "/response");

        assertEquals(200, one.status(), () -> one.body() + application.log());
        assertEquals(200, inAResponse.status(), () -> inAResponse.body() + application.log());
        assertEquals(one.body(), inAResponse.body());
        assertTrue(one.body().contains("Candide"), one.body());
    }

    @Test
    void anEntityWithPublicFieldsIsAcceptedAndReturnedAsItIs(VidocqApplication application) {
        VidocqResponse created = application.post("/api/notes", JSON, "{\"text\":\"remember\"}");

        assertEquals(200, created.status(), () -> created.body() + application.log());
        assertTrue(created.body().contains("\"text\":\"remember\""), created.body());

        VidocqResponse list = application.get("/api/notes");
        assertEquals(200, list.status(), () -> list.body() + application.log());
        assertTrue(list.body().contains("remember"), list.body());
    }

    @Test
    void anEntityWithALegacyDateAndATransientFieldIsAcceptedAndReturnedAsItIs(VidocqApplication application) {
        VidocqResponse created = application.post("/api/visits", JSON,
                "{\"visitor\":\"Hugo\",\"arrived\":\"2026-03-04T10:15:30Z\",\"cache\":\"from the client\"}");

        assertEquals(200, created.status(), () -> created.body() + application.log());
        assertTrue(created.body().contains("\"visitor\":\"Hugo\""), created.body());
        assertTrue(created.body().contains("\"arrived\":\"2026-03-04T10:15:30Z[UTC]\""), created.body());
        assertTrue(!created.body().contains("cache"), "the transient field is not a property: " + created.body());

        VidocqResponse list = application.get("/api/visits");
        assertEquals(200, list.status(), () -> list.body() + application.log());
        assertTrue(list.body().contains("Hugo"), list.body());
    }
}

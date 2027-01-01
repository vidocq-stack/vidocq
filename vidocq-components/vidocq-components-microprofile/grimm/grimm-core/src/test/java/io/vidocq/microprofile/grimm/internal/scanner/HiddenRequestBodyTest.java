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
package io.vidocq.microprofile.grimm.internal.scanner;

import io.vidocq.microprofile.grimm.internal.config.ScanConfig;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request entity marked hidden is not published, whether or not the method also declares the content of the body. */
class HiddenRequestBodyTest {

    private static final String JSON = "application/json";

    public static final class Internal {
        public String code;
    }

    @Path("/hidden-bodies")
    static class Resource {
        @POST
        @Path("explicit-content")
        public String explicitContent(
                @Schema(hidden = true) @RequestBody(content = @Content(mediaType = JSON)) Internal internal) {
            return internal.code;
        }

        @POST
        @Path("hidden-content-schema")
        public String hiddenContentSchema(
                @RequestBody(content = @Content(mediaType = JSON, schema = @Schema(hidden = true))) Internal internal) {
            return internal.code;
        }

        @POST
        @Path("visible")
        public String visible(@RequestBody(content = @Content(mediaType = JSON)) Internal internal) {
            return internal.code;
        }
    }

    private static OpenAPI scan() {
        return new AnnotationScanner(ScanConfig.defaultConfig()).scanClasses(List.of(Resource.class));
    }

    private static org.eclipse.microprofile.openapi.models.media.Schema schemaOf(OpenAPI model, String path) {
        return model.getPaths().getPathItem(path).getPOST().getRequestBody().getContent().getMediaType(JSON)
                .getSchema();
    }

    @Test
    void a_hidden_entity_has_no_schema_when_the_content_is_declared() {
        OpenAPI model = scan();

        assertNull(schemaOf(model, "/hidden-bodies/explicit-content"));
    }

    @Test
    void a_hidden_content_schema_publishes_no_schema() {
        OpenAPI model = scan();

        assertNull(schemaOf(model, "/hidden-bodies/hidden-content-schema"));
    }

    @Test
    void a_visible_entity_is_still_described() {
        OpenAPI model = scan();

        assertNotNull(schemaOf(model, "/hidden-bodies/visible"));
        assertTrue(model.getComponents().getSchemas().containsKey("Internal"));
    }
}

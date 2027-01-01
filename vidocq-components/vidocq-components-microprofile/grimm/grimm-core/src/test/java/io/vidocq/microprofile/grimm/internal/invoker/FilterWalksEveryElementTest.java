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
package io.vidocq.microprofile.grimm.internal.invoker;

import io.vidocq.microprofile.grimm.internal.config.FilterConfig;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.callbacks.Callback;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.vidocq.microprofile.grimm.internal.invoker.FilterTraversalTest.DROP;
import static io.vidocq.microprofile.grimm.internal.invoker.FilterTraversalTest.KEEP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The filter sees every element of the model, wherever it sits: the path items of webhooks, of the components and of
 * callbacks, the content of reusable responses and request bodies, and the schemas nested in other schemas.
 */
class FilterWalksEveryElementTest {

    private static final String JSON = "application/json";
    private static final String HOOK = "hook";

    private final FilterInvoker invoker = new FilterInvoker();

    private OpenAPI filter(OpenAPI model) {
        return invoker.applyFilter(model, new FilterConfig(FilterTraversalTest.DroppingFilter.class.getName(), null));
    }

    private static Operation internal() {
        return OASFactory.createOperation().description(DROP)
                .addServer(OASFactory.createServer().url("https://internal.example.com").description(DROP))
                .addParameter(OASFactory.createParameter().name("debug").description(DROP));
    }

    @Test
    void the_path_items_of_webhooks_and_components_are_filtered_like_the_paths() {
        OpenAPI model = OASFactory.createOpenAPI()
                .addWebhook(HOOK, OASFactory.createPathItem().POST(internal()).description(KEEP))
                .addWebhook("gone", OASFactory.createPathItem().description(DROP))
                .components(OASFactory.createComponents()
                        .addPathItem("shared", OASFactory.createPathItem().GET(internal()).description(KEEP))
                        .addPathItem("gone", OASFactory.createPathItem().description(DROP)));

        filter(model);

        assertEquals(List.of(HOOK), List.copyOf(model.getWebhooks().keySet()));
        assertNull(model.getWebhooks().get(HOOK).getPOST(), "the operation the filter dropped");
        assertEquals(List.of("shared"), List.copyOf(model.getComponents().getPathItems().keySet()));
        assertNull(model.getComponents().getPathItems().get("shared").getGET());
    }

    @Test
    void the_path_items_of_callbacks_are_filtered() {
        Callback callback = OASFactory.createCallback()
                .addPathItem("{$request.body#/url}", OASFactory.createPathItem().POST(internal()).description(KEEP))
                .addPathItem("gone", OASFactory.createPathItem().description(DROP));
        Operation op = OASFactory.createOperation().addCallback("onEvent", callback);
        OpenAPI model = OASFactory.createOpenAPI()
                .paths(OASFactory.createPaths().addPathItem("/items", OASFactory.createPathItem().GET(op)))
                .components(OASFactory.createComponents().addCallback("shared", OASFactory.createCallback()
                        .addPathItem("x", OASFactory.createPathItem().PUT(internal()).description(KEEP))));

        filter(model);

        Callback filtered = model.getPaths().getPathItem("/items").getGET().getCallbacks().get("onEvent");
        assertEquals(List.of("{$request.body#/url}"), List.copyOf(filtered.getPathItems().keySet()));
        assertNull(filtered.getPathItems().get("{$request.body#/url}").getPOST());
        assertNull(model.getComponents().getCallbacks().get("shared").getPathItems().get("x").getPUT());
    }

    @Test
    void the_content_of_reusable_responses_request_bodies_and_parameters_is_filtered() {
        OpenAPI model = OASFactory.createOpenAPI().components(OASFactory.createComponents()
                .addResponse("r", OASFactory.createAPIResponse().description(KEEP)
                        .content(OASFactory.createContent().addMediaType(JSON,
                                OASFactory.createMediaType().schema(OASFactory.createSchema().description(DROP))))
                        .addHeader("h", OASFactory.createHeader().description(DROP)))
                .addRequestBody("b", OASFactory.createRequestBody().description(KEEP)
                        .content(OASFactory.createContent().addMediaType(JSON,
                                OASFactory.createMediaType().schema(OASFactory.createSchema().description(DROP)))))
                .addParameter("p", OASFactory.createParameter().description(KEEP)
                        .schema(OASFactory.createSchema().description(DROP))));

        filter(model);

        var response = model.getComponents().getResponses().get("r");
        assertNull(response.getContent().getMediaType(JSON).getSchema());
        assertTrue(response.getHeaders().isEmpty());
        assertNull(model.getComponents().getRequestBodies().get("b").getContent().getMediaType(JSON).getSchema());
        assertNull(model.getComponents().getParameters().get("p").getSchema());
    }

    @Test
    void the_schemas_nested_in_a_schema_are_filtered() {
        var nested = OASFactory.createSchema().description(KEEP)
                .addProperty("secret", OASFactory.createSchema().description(DROP))
                .addProperty("name", OASFactory.createSchema().description(KEEP))
                .items(OASFactory.createSchema().description(KEEP)
                        .addProperty("inner", OASFactory.createSchema().description(DROP)))
                .addAllOf(OASFactory.createSchema().description(DROP))
                .addAllOf(OASFactory.createSchema().description(KEEP));
        OpenAPI model = OASFactory.createOpenAPI().components(OASFactory.createComponents().addSchema("s", nested));

        filter(model);

        var schema = model.getComponents().getSchemas().get("s");
        assertEquals(List.of("name"), List.copyOf(schema.getProperties().keySet()));
        assertEquals(1, schema.getAllOf().size());
        assertNotNull(schema.getItems());
        assertTrue(schema.getItems().getProperties() == null || schema.getItems().getProperties().isEmpty());
    }
}

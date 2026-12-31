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
package io.vidocq.microprofile.grimm.internal.merger;

import io.vidocq.microprofile.grimm.internal.model.AbstractExtensibleRef;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.callbacks.Callback;
import org.eclipse.microprofile.openapi.models.parameters.RequestBody;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.Paths;
import org.eclipse.microprofile.openapi.models.ExternalDocumentation;
import org.eclipse.microprofile.openapi.models.Components;
import org.eclipse.microprofile.openapi.models.info.Info;
import org.eclipse.microprofile.openapi.models.media.Content;
import org.eclipse.microprofile.openapi.models.media.MediaType;
import org.eclipse.microprofile.openapi.models.media.Schema;
import org.eclipse.microprofile.openapi.models.responses.APIResponse;
import org.eclipse.microprofile.openapi.models.responses.APIResponses;
import org.eclipse.microprofile.openapi.models.tags.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ModelMerger}.
 *
 * Spec "Processing rules": priority order is annotations > static file > OASModelReader.
 */
class ModelMergerTest {

    @Test
    void merge_prioritizesAnnotationOverReader() {
        // Spec §4.4: Annotation has highest priority
        OpenAPI annotationModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Annotation API", "1.0.0"));

        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Reader API", "2.0.0"));

        ModelMerger merger = new ModelMerger();
        OpenAPI result = merger.merge(List.of(
            new AnnotationSource(annotationModel),
            new ReaderSource(readerModel)
        ));

        assertEquals("Annotation API", result.getInfo().getTitle(),
            "Annotation model should take priority");
    }

    @Test
    void merge_prioritizesStaticFileOverReader() {
        // Spec "Processing rules": the OASModelReader builds the starting model, then
        // "conflicting elements from the static file will override the values from the original model".
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Static API", "1.0.0"));

        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Reader API", "2.0.0"));

        ModelMerger merger = new ModelMerger();
        OpenAPI result = merger.merge(List.of(
            new StaticFileSource(staticModel),
            new ReaderSource(readerModel)
        ));

        assertEquals("Static API", result.getInfo().getTitle(),
            "Static file should take priority over the reader model");
    }

    @Test
    void merge_staticFileOverridesConflictingReaderElementsAndAnnotationsOverrideBoth() {
        // Spec "Processing rules": 2. OASModelReader, 3. static file (overrides conflicts),
        // 4. annotations ("further overriding any conflicting elements").
        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
                .paths(OASFactory.createObject(Paths.class)
                        .addPathItem("/shared", OASFactory.createObject(PathItem.class).summary("reader")
                                .GET(OASFactory.createObject(Operation.class).operationId("readerOp")))
                        .addPathItem("/reader-only", OASFactory.createObject(PathItem.class).summary("reader")))
                .components(OASFactory.createObject(Components.class)
                        .addSchema("Pet", OASFactory.createObject(Schema.class).description("reader")))
                .tags(List.of(OASFactory.createObject(Tag.class).name("t").description("reader")));
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
                .paths(OASFactory.createObject(Paths.class)
                        .addPathItem("/shared", OASFactory.createObject(PathItem.class).summary("static")
                                .GET(OASFactory.createObject(Operation.class).operationId("staticOp"))))
                .components(OASFactory.createObject(Components.class)
                        .addSchema("Pet", OASFactory.createObject(Schema.class).description("static")))
                .tags(List.of(OASFactory.createObject(Tag.class).name("t").description("static")));
        OpenAPI annotationModel = OASFactory.createObject(OpenAPI.class)
                .paths(OASFactory.createObject(Paths.class)
                        .addPathItem("/shared", OASFactory.createObject(PathItem.class)
                                .GET(OASFactory.createObject(Operation.class).operationId("annotationOp"))));

        OpenAPI readerAndStatic = new ModelMerger().merge(List.of(
                new ReaderSource(readerModel), new StaticFileSource(staticModel)));
        assertAll(
                () -> assertEquals("static", readerAndStatic.getPaths().getPathItem("/shared").getSummary()),
                () -> assertEquals("staticOp",
                        readerAndStatic.getPaths().getPathItem("/shared").getGET().getOperationId()),
                () -> assertEquals("reader", readerAndStatic.getPaths().getPathItem("/reader-only").getSummary()),
                () -> assertEquals("static", readerAndStatic.getComponents().getSchemas().get("Pet").getDescription()),
                () -> assertEquals("static", readerAndStatic.getTags().get(0).getDescription()));

        OpenAPI all = new ModelMerger().merge(List.of(
                new AnnotationSource(annotationModel), new StaticFileSource(staticModel),
                new ReaderSource(readerModel)));
        assertEquals("annotationOp", all.getPaths().getPathItem("/shared").getGET().getOperationId());
    }

    @Test
    void merge_allThreeSources() {
        // Spec §4.4: Complete priority chain
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
            .openapi("3.1.0")
            .info(createInfo("Static API", "1.0.0"));

        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Reader API", "2.0.0"));

        OpenAPI annotationModel = OASFactory.createObject(OpenAPI.class)
            .info(createInfo("Annotation API", "3.0.0"));

        ModelMerger merger = new ModelMerger();
        OpenAPI result = merger.merge(List.of(
            new StaticFileSource(staticModel),
            new ReaderSource(readerModel),
            new AnnotationSource(annotationModel)
        ));

        // Annotation has highest priority for info
        assertEquals("Annotation API", result.getInfo().getTitle());
        // Static file sets openapi version, not overridden
        assertEquals("3.1.0", result.getOpenapi());
    }

    @Test
    void merge_nullModelsAreSkipped() {
        // Null models should not cause errors
        ModelMerger merger = new ModelMerger();
        OpenAPI result = merger.merge(List.of(
            new AnnotationSource(null),
            new ReaderSource(null),
            new StaticFileSource(null)
        ));

        assertNotNull(result);
    }

    private Info createInfo(String title, String version) {
        return OASFactory.createObject(Info.class)
            .title(title)
            .version(version);
    }

    // ---------------- Additional coverage (spec §4.4) ----------------

    @Test
    void merge_emptySourceList_returnsEmptyModel() {
        // Absent sources → non-null but skeleton model.
        OpenAPI result = new ModelMerger().merge(List.of());
        assertNotNull(result);
        assertNull(result.getInfo());
        assertNull(result.getPaths());
    }

    @Test
    void merge_onlyStaticFile_returnedAsIs() {
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
                .openapi("3.1.0")
                .info(createInfo("Static API", "1.0"));
        OpenAPI result = new ModelMerger().merge(List.of(new StaticFileSource(staticModel)));
        assertEquals("3.1.0", result.getOpenapi());
        assertEquals("Static API", result.getInfo().getTitle());
    }

    @Test
    void merge_annotationPathOverridesStaticPath() {
        // Same path key present in both → annotation wins (highest priority).
        OpenAPI staticModel = withPath("/pets", "listPetsStatic");
        OpenAPI annotationModel = withPath("/pets", "listPetsAnnotation");

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(staticModel),
                new AnnotationSource(annotationModel)));

        assertEquals("listPetsAnnotation",
                result.getPaths().getPathItem("/pets").getGET().getOperationId());
    }

    @Test
    void merge_pathsAreUnionedAcrossSources() {
        // Different keys → union, with each source contributing its own path.
        OpenAPI staticModel = withPath("/a", "fromStatic");
        OpenAPI readerModel = withPath("/b", "fromReader");
        OpenAPI annotationModel = withPath("/c", "fromAnnotation");

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(staticModel),
                new ReaderSource(readerModel),
                new AnnotationSource(annotationModel)));

        assertEquals("fromStatic", result.getPaths().getPathItem("/a").getGET().getOperationId());
        assertEquals("fromReader", result.getPaths().getPathItem("/b").getGET().getOperationId());
        assertEquals("fromAnnotation", result.getPaths().getPathItem("/c").getGET().getOperationId());
    }

    @Test
    void merge_annotationTagsAreMergedWithStaticTags() {
        // Tags are merged by name to avoid dropping lower-priority declarations.
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
                .tags(List.of(OASFactory.createObject(Tag.class).name("legacy")));
        OpenAPI annotationModel = OASFactory.createObject(OpenAPI.class)
                .tags(List.of(OASFactory.createObject(Tag.class).name("modern")));

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(staticModel),
                new AnnotationSource(annotationModel)));

        assertEquals(2, result.getTags().size());
        assertTrue(result.getTags().stream().anyMatch(t -> "legacy".equals(t.getName())));
        assertTrue(result.getTags().stream().anyMatch(t -> "modern".equals(t.getName())));
    }

    @Test
    void merge_staticFileOverridesReaderInfo() {
        OpenAPI staticModel = OASFactory.createObject(OpenAPI.class)
                .info(createInfo("Static", "1.0"));
        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
                .info(createInfo("Reader", "2.0"));

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(staticModel),
                new ReaderSource(readerModel)));

        assertEquals("Static", result.getInfo().getTitle());
        assertEquals("1.0", result.getInfo().getVersion());
    }

    @Test
    void merge_componentsMapsAreUnionedAcrossSources() {
        Components staticComponents = OASFactory.createObject(Components.class)
                .schemas(Map.of("StaticSchema", OASFactory.createObject(Schema.class).type(List.of(Schema.SchemaType.OBJECT))));
        Components readerComponents = OASFactory.createObject(Components.class)
                .schemas(Map.of("ReaderSchema", OASFactory.createObject(Schema.class).type(List.of(Schema.SchemaType.OBJECT))));
        Components annotationComponents = OASFactory.createObject(Components.class)
                .schemas(Map.of("AnnotationSchema", OASFactory.createObject(Schema.class).type(List.of(Schema.SchemaType.OBJECT))));

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(OASFactory.createObject(OpenAPI.class).components(staticComponents)),
                new ReaderSource(OASFactory.createObject(OpenAPI.class).components(readerComponents)),
                new AnnotationSource(OASFactory.createObject(OpenAPI.class).components(annotationComponents))));

        assertNotNull(result.getComponents());
        assertNotNull(result.getComponents().getSchemas().get("StaticSchema"));
        assertNotNull(result.getComponents().getSchemas().get("ReaderSchema"));
        assertNotNull(result.getComponents().getSchemas().get("AnnotationSchema"));
    }

    @Test
    void merge_samePathCombinesOperationTags() {
        OpenAPI readerModel = withPathAndTags("/availability", "reader-op", "Availability");
        OpenAPI annotationModel = withPathAndTags("/availability", "annotation-op", "Get Flights");

        OpenAPI result = new ModelMerger().merge(List.of(
                new ReaderSource(readerModel),
                new AnnotationSource(annotationModel)));

        Operation get = result.getPaths().getPathItem("/availability").getGET();
        assertEquals("annotation-op", get.getOperationId());
        assertEquals(2, get.getTags().size());
        assertTrue(get.getTags().contains("Availability"));
        assertTrue(get.getTags().contains("Get Flights"));
    }

    @Test
    void merge_preservesReaderTopLevelMetadataNotHandledByScanner() {
        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class);
        readerModel.setExternalDocs(OASFactory.createObject(ExternalDocumentation.class)
                .description("reader-doc")
                .url("https://example.com/reader"));
        readerModel.setJsonSchemaDialect("https://json-schema.org/draft/2020-12/schema");
        readerModel.setWebhooks(Map.of("bookingEvent", OASFactory.createObject(PathItem.class)
                .PUT(OASFactory.createObject(Operation.class).operationId("bookingWebhook"))));

        OpenAPI result = new ModelMerger().merge(List.of(
                new ReaderSource(readerModel),
                new AnnotationSource(OASFactory.createObject(OpenAPI.class))));

        assertEquals("reader-doc", result.getExternalDocs().getDescription());
        assertEquals("https://json-schema.org/draft/2020-12/schema", result.getJsonSchemaDialect());
        assertNotNull(result.getWebhooks().get("bookingEvent").getPUT());
    }

    @Test
    void merge_componentsCallbacksPreserveReaderRefWhenAnnotationHasSameKey() {
        var readerCallback = OASFactory.createObject(org.eclipse.microprofile.openapi.models.callbacks.Callback.class)
                .ref("#/components/callbacks/availabilityCallback");
        OpenAPI readerModel = OASFactory.createObject(OpenAPI.class)
                .components(OASFactory.createObject(Components.class)
                        .callbacks(Map.of("availabilityCallbackRef", readerCallback)));

        var annotationCallback = OASFactory.createObject(org.eclipse.microprofile.openapi.models.callbacks.Callback.class);
        OpenAPI annotationModel = OASFactory.createObject(OpenAPI.class)
                .components(OASFactory.createObject(Components.class)
                        .callbacks(Map.of("availabilityCallbackRef", annotationCallback)));

        OpenAPI result = new ModelMerger().merge(List.of(
                new ReaderSource(readerModel),
                new AnnotationSource(annotationModel)));

        assertEquals("#/components/callbacks/availabilityCallback",
                result.getComponents().getCallbacks().get("availabilityCallbackRef").getRef());
    }

    @Test
    void merge_mediaTypeSchemaKeepsItemsWhenAnnotationAddsRef() {
        Schema readerSchema = OASFactory.createObject(Schema.class)
                .type(List.of(Schema.SchemaType.ARRAY))
                .items(OASFactory.createObject(Schema.class)
                        .ref("#/components/schemas/Availability"));
        MediaType readerMediaType = OASFactory.createObject(MediaType.class).schema(readerSchema);
        Content readerContent = OASFactory.createObject(Content.class).addMediaType("application/json", readerMediaType);
        APIResponse readerResponse = OASFactory.createObject(APIResponse.class).content(readerContent);
        APIResponses readerResponses = OASFactory.createObject(APIResponses.class).addAPIResponse("200", readerResponse);

        Schema annotationSchema = OASFactory.createObject(Schema.class).ref("#/components/schemas/Flight");
        MediaType annotationMediaType = OASFactory.createObject(MediaType.class).schema(annotationSchema);
        Content annotationContent = OASFactory.createObject(Content.class).addMediaType("application/json", annotationMediaType);
        APIResponse annotationResponse = OASFactory.createObject(APIResponse.class).content(annotationContent);
        APIResponses annotationResponses = OASFactory.createObject(APIResponses.class).addAPIResponse("200", annotationResponse);

        OpenAPI result = new ModelMerger().merge(List.of(
                new ReaderSource(withResponses("/availability", readerResponses)),
                new AnnotationSource(withResponses("/availability", annotationResponses))));

        Schema merged = result.getPaths().getPathItem("/availability").getGET()
                .getResponses().getAPIResponse("200")
                .getContent().getMediaType("application/json").getSchema();
        assertEquals("#/components/schemas/Flight", merged.getRef());
        assertNotNull(merged.getItems());
        assertEquals("#/components/schemas/Availability", merged.getItems().getRef());
    }

    @Test
    void merge_verbatimRefSurvivesACollidingMediaTypeSchemaInBothDirections() {
        // A static-file $ref such as Pet.yaml is a document reference, not a component short name:
        // copying it while merging must not expand it to #/components/schemas/Pet.yaml.
        Schema verbatim = OASFactory.createObject(Schema.class);
        io.vidocq.microprofile.grimm.internal.model.AbstractExtensibleRef.setVerbatimRef(verbatim, "Pet.yaml");
        Schema plain = OASFactory.createObject(Schema.class).description("d");

        // static (verbatim ref) under annotations (no ref)
        assertEquals("Pet.yaml", mergedResponseSchema(
                new StaticFileSource(withResponseSchema(verbatim)),
                new AnnotationSource(withResponseSchema(plain))).getRef());

        // annotations (verbatim ref) under a reader source (no ref)
        Schema verbatim2 = OASFactory.createObject(Schema.class);
        io.vidocq.microprofile.grimm.internal.model.AbstractExtensibleRef.setVerbatimRef(verbatim2, "Pet.yaml");
        assertEquals("Pet.yaml", mergedResponseSchema(
                new AnnotationSource(withResponseSchema(verbatim2)),
                new ReaderSource(withResponseSchema(OASFactory.createObject(Schema.class).description("d")))).getRef());
    }

    @Test
    void merge_verbatimRefSurvivesACollidingComponentCallback() {
        // callbacks.yaml is a document reference: copying it must not expand it to
        // #/components/callbacks/callbacks.yaml.
        // The reader model is the lower source, the static file the higher one.
        Callback fromReader = OASFactory.createObject(Callback.class)
                .addPathItem("{$request.body#/url}", OASFactory.createObject(PathItem.class)
                        .POST(OASFactory.createObject(Operation.class).operationId("notify")));
        Callback fromStaticFile = OASFactory.createObject(Callback.class);
        AbstractExtensibleRef.setVerbatimRef(fromStaticFile, "callbacks.yaml");

        OpenAPI result = new ModelMerger().merge(List.of(
                new StaticFileSource(OASFactory.createObject(OpenAPI.class).components(
                        OASFactory.createObject(Components.class).callbacks(Map.of("cb", fromStaticFile)))),
                new ReaderSource(OASFactory.createObject(OpenAPI.class).components(
                        OASFactory.createObject(Components.class).callbacks(Map.of("cb", fromReader))))));

        Callback merged = result.getComponents().getCallbacks().get("cb");
        assertEquals("callbacks.yaml", merged.getRef());
        assertNotNull(merged.getPathItem("{$request.body#/url}"));
    }

    @Test
    void merge_verbatimRefSurvivesACollidingPathItemRequestBodyAndResponse() {
        OpenAPI lower = OASFactory.createObject(OpenAPI.class).paths(OASFactory.createObject(Paths.class)
                .addPathItem("/p", OASFactory.createObject(PathItem.class).summary("static")
                        .GET(OASFactory.createObject(Operation.class)
                                .requestBody(OASFactory.createObject(RequestBody.class).description("static"))
                                .responses(OASFactory.createObject(APIResponses.class).addAPIResponse("200",
                                        OASFactory.createObject(APIResponse.class).description("static"))))));

        PathItem item = OASFactory.createObject(PathItem.class);
        AbstractExtensibleRef.setVerbatimRef(item, "item.yaml");
        RequestBody body = OASFactory.createObject(RequestBody.class);
        AbstractExtensibleRef.setVerbatimRef(body, "body.yaml");
        APIResponse response = OASFactory.createObject(APIResponse.class);
        AbstractExtensibleRef.setVerbatimRef(response, "response.yaml");
        item.setGET(OASFactory.createObject(Operation.class).requestBody(body)
                .responses(OASFactory.createObject(APIResponses.class).addAPIResponse("200", response)));
        OpenAPI higher = OASFactory.createObject(OpenAPI.class)
                .paths(OASFactory.createObject(Paths.class).addPathItem("/p", item));

        PathItem merged = new ModelMerger().merge(List.of(new StaticFileSource(lower), new AnnotationSource(higher)))
                .getPaths().getPathItem("/p");

        assertAll(
                () -> assertEquals("item.yaml", merged.getRef()),
                () -> assertEquals("body.yaml", merged.getGET().getRequestBody().getRef()),
                () -> assertEquals("response.yaml", merged.getGET().getResponses().getAPIResponse("200").getRef()),
                () -> assertEquals("static", merged.getSummary(), "the merge path, not a replacement"),
                () -> assertEquals("static", merged.getGET().getRequestBody().getDescription()),
                () -> assertEquals("static", merged.getGET().getResponses().getAPIResponse("200").getDescription()));
    }

    @Test
    @SuppressWarnings("deprecation") // getAdditionalPropertiesBoolean: the form under test
    void merge_collidingMediaTypeSchemaTakesEveryPropertyOfTheHigherSource() {
        // §4.4: annotations win on conflict, property by property, at the same position; what only
        // the static file says stays (BUG-20261004-04).
        Schema fromStaticFile = OASFactory.createObject(Schema.class)
                .type(List.of(Schema.SchemaType.STRING))
                .description("static")
                .minLength(1)
                .required(List.of("kept"));
        Schema fromAnnotations = OASFactory.createObject(Schema.class)
                .minimum(BigDecimal.ONE)
                .maxLength(5)
                .pattern("[a-z]+")
                .readOnly(Boolean.TRUE)
                .examples(List.of("abc"))
                .contentMediaType("text/plain")
                .not(OASFactory.createObject(Schema.class).pattern("x"))
                .additionalPropertiesBoolean(Boolean.FALSE)
                .required(List.of())
                .addExtension("x-a", "v");

        Schema merged = mergedResponseSchema(
                new StaticFileSource(withResponseSchema(fromStaticFile)),
                new AnnotationSource(withResponseSchema(fromAnnotations)));

        assertEquals(List.of(Schema.SchemaType.STRING), merged.getType());
        assertEquals("static", merged.getDescription());
        assertEquals(1, merged.getMinLength());
        assertEquals(List.of("kept"), merged.getRequired(), "an empty list does not wipe the lower source's");
        assertEquals(BigDecimal.ONE, merged.getMinimum());
        assertEquals(5, merged.getMaxLength());
        assertEquals("[a-z]+", merged.getPattern());
        assertEquals(true, merged.getReadOnly());
        assertEquals(List.of("abc"), merged.getExamples());
        assertEquals("text/plain", merged.getContentMediaType());
        assertEquals("x", merged.getNot().getPattern());
        assertEquals(false, merged.getAdditionalPropertiesBoolean());
        assertEquals("v", merged.getExtensions().get("x-a"));
    }

    @Test
    void merge_explicitEmptyValuesOfTheHigherSourceStillOverride() {
        // Only an empty type, enum, required or properties leaves the lower source's value in place
        // (as before the property-table merge); any other property or extension is copied as given.
        Schema fromStaticFile = OASFactory.createObject(Schema.class)
                .defaultValue(List.of("old"))
                .type(List.of(Schema.SchemaType.ARRAY))
                .addExtension("x-tags", List.of("old"));
        Schema fromAnnotations = OASFactory.createObject(Schema.class)
                .defaultValue(List.of())
                .constValue(Map.of())
                .type(List.of())
                .addExtension("x-tags", List.of());

        Schema merged = mergedResponseSchema(
                new StaticFileSource(withResponseSchema(fromStaticFile)),
                new AnnotationSource(withResponseSchema(fromAnnotations)));

        assertAll(
                () -> assertEquals(List.of(), merged.getDefaultValue()),
                () -> assertEquals(Map.of(), merged.getConstValue()),
                () -> assertEquals(List.of(), merged.getExtensions().get("x-tags")),
                () -> assertEquals(List.of(Schema.SchemaType.ARRAY), merged.getType()));
    }

    @Test
    void merge_collidingNestedPropertySchemaTakesEveryPropertyOfTheHigherSource() {
        Schema fromStaticFile = OASFactory.createObject(Schema.class)
                .addProperty("a", OASFactory.createObject(Schema.class).type(List.of(Schema.SchemaType.INTEGER)))
                .items(OASFactory.createObject(Schema.class).format("int32"));
        Schema fromAnnotations = OASFactory.createObject(Schema.class)
                .addProperty("a", OASFactory.createObject(Schema.class).minimum(BigDecimal.TEN))
                .items(OASFactory.createObject(Schema.class).maximum(BigDecimal.TEN));

        Schema merged = mergedResponseSchema(
                new StaticFileSource(withResponseSchema(fromStaticFile)),
                new AnnotationSource(withResponseSchema(fromAnnotations)));

        Schema a = merged.getProperties().get("a");
        assertEquals(List.of(Schema.SchemaType.INTEGER), a.getType());
        assertEquals(BigDecimal.TEN, a.getMinimum());
        assertEquals("int32", merged.getItems().getFormat());
        assertEquals(BigDecimal.TEN, merged.getItems().getMaximum());
    }

    private static Schema mergedResponseSchema(ModelSource lower, ModelSource higher) {
        return new ModelMerger().merge(List.of(lower, higher)).getPaths().getPathItem("/p").getGET()
                .getResponses().getAPIResponse("200").getContent().getMediaType("application/json").getSchema();
    }

    private OpenAPI withResponseSchema(Schema schema) {
        MediaType mediaType = OASFactory.createObject(MediaType.class).schema(schema);
        Content content = OASFactory.createObject(Content.class).addMediaType("application/json", mediaType);
        APIResponses responses = OASFactory.createObject(APIResponses.class)
                .addAPIResponse("200", OASFactory.createObject(APIResponse.class).content(content));
        return withResponses("/p", responses);
    }

    private OpenAPI withPath(String path, String opId) {
        OpenAPI api = OASFactory.createObject(OpenAPI.class);
        Paths paths = OASFactory.createObject(Paths.class);
        PathItem item = OASFactory.createObject(PathItem.class);
        item.setGET(OASFactory.createObject(Operation.class).operationId(opId));
        paths.addPathItem(path, item);
        api.setPaths(paths);
        return api;
    }

    private OpenAPI withPathAndTags(String path, String opId, String tag) {
        OpenAPI api = OASFactory.createObject(OpenAPI.class);
        Paths paths = OASFactory.createObject(Paths.class);
        PathItem item = OASFactory.createObject(PathItem.class);
        item.setGET(OASFactory.createObject(Operation.class)
                .operationId(opId)
                .tags(List.of(tag)));
        paths.addPathItem(path, item);
        api.setPaths(paths);
        return api;
    }

    private OpenAPI withResponses(String path, APIResponses responses) {
        OpenAPI api = OASFactory.createObject(OpenAPI.class);
        PathItem item = OASFactory.createObject(PathItem.class)
                .GET(OASFactory.createObject(Operation.class).responses(responses));
        api.setPaths(OASFactory.createObject(Paths.class).addPathItem(path, item));
        return api;
    }
}


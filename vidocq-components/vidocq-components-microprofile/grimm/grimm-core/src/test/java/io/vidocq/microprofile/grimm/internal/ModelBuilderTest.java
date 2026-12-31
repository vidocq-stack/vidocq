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
package io.vidocq.microprofile.grimm.internal;

import io.vidocq.microprofile.grimm.internal.config.GrimmConfig;
import io.vidocq.microprofile.grimm.internal.reader.StaticFileReader;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Application;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.OASModelReader;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.Paths;
import org.eclipse.microprofile.openapi.models.info.Info;
import org.eclipse.microprofile.openapi.models.servers.Server;
import org.eclipse.microprofile.openapi.models.tags.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link ModelBuilder}: the pipeline of the MP OpenAPI 4.2 "Processing rules" (§4.4) — reader,
 * static file, compile-time fragments and scan, merge, default info.
 */
class ModelBuilderTest {

    private static final String DEFAULT_TITLE = "Generated API";
    private static final String STATIC_FILE = "META-INF/openapi.yaml";

    /** Reader of the test: a starting model with a path and a blank info. */
    public static final class BlankInfoReader implements OASModelReader {
        @Override
        public OpenAPI buildModel() {
            Paths paths = OASFactory.createObject(Paths.class).addPathItem("/from-reader",
                    OASFactory.createObject(PathItem.class));
            return OASFactory.createObject(OpenAPI.class)
                    .info(OASFactory.createObject(Info.class).title(" "))
                    .paths(paths);
        }
    }

    /** The JAX-RS application of the test: its resources are served under {@code /api}. */
    @ApplicationPath("api/")
    public static final class ApiApplication extends Application {
    }

    /** A resource the run-time scan describes. */
    @Path("/pets")
    public static final class PetResource {
        @GET
        @Path("/{id}")
        public String find(@PathParam("id") long id) {
            return "pet " + id;
        }
    }

    /** An application at the root: its resources keep their own paths. */
    @ApplicationPath("/")
    public static final class RootApplication extends Application {
    }

    @AfterEach
    void cleanup() {
        StaticFileReader.clearExplicitDocument();
    }

    @Test
    void nullInputsBuildADefaultDocument() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");

        OpenAPI model = new ModelBuilder().build(null, null);

        assertEquals("3.1.0", model.getOpenapi());
        assertEquals(DEFAULT_TITLE, model.getInfo().getTitle());
        assertEquals("1.0", model.getInfo().getVersion());
    }

    @Test
    void theReaderModelIsTheStartingPointAndItsBlankInfoIsCompleted() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");
        GrimmConfig config = GrimmConfig.fromMap(Map.of("mp.openapi.model.reader", BlankInfoReader.class.getName()));

        OpenAPI model = new ModelBuilder().build(config, List.of());

        assertNotNull(model.getPaths().getPathItem("/from-reader"));
        assertEquals(DEFAULT_TITLE, model.getInfo().getTitle());
    }

    @Test
    void aCompileTimeFragmentReplacesTheScanOfItsResource() {
        // CG-06: a $$GrimmModel companion contributes its JSON fragment; the class is not scanned.
        ContributionRegistry.resetForTests();
        Class<?> resource = new ContributionFixtures().resourceWithCompanion("fixture.Fragmented", null,
                "{\"paths\":{\"/generated\":{\"get\":{\"operationId\":\"fromFragment\"}}}}");

        OpenAPI model = new ModelBuilder().build(GrimmConfig.defaults(), List.of(resource));

        assertEquals("fromFragment", model.getPaths().getPathItem("/generated").getGET().getOperationId());
        assertEquals(1, ContributionRegistry.preGeneratedHits());
        assertEquals(0, ContributionRegistry.scanFallbacks());
    }

    /**
     * A class with a compile-time fragment is not scanned, yet its {@code @OpenAPIDefinition} is still read (grimm
     * BUG-20261030-02): the fragment carries paths only. The test class path holds a static {@code openapi.yaml}
     * whose info wins, as the specification orders, so the definition's tags tell.
     */
    @Test
    void theDefinitionOfAClassWithACompanionIsRead() {
        OpenAPI model = new ModelBuilder().build(GrimmConfig.defaults(), List.of(DefinedResource.class));

        assertEquals(List.of("library"), model.getTags().stream().map(Tag::getName).toList());
        assertNotNull(model.getPaths().getPathItem("/defined"));
    }

    /**
     * MP OpenAPI 4.1 §3.1.1, "Core configurations": the scan keys say which classes are read. A class described at
     * compilation follows them as a scanned one does: what it contributes, its schemas included, stays out of the
     * document (BUG-20261205-40).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "mp.openapi.scan.disable          | true",
        "mp.openapi.scan.packages         | com.other",
        "mp.openapi.scan.classes          | com.other.Resource",
        "mp.openapi.scan.exclude.packages | fixture.hidden",
        "mp.openapi.scan.exclude.packages | fixture",
        "mp.openapi.scan.exclude.classes  | fixture.hidden.Admin"
    })
    void theScanKeysKeepAFragmentOutOfTheDocument(String key, String value) {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");
        ContributionRegistry.resetForTests();

        OpenAPI model = new ModelBuilder().build(GrimmConfig.fromMap(Map.of(key, value)), List.of(hiddenAdmin()));

        assertNull(model.getPaths().getPathItems());
        String document = OpenApiSerializers.toJson(model);
        assertFalse(document.contains("admin"), document);
        assertFalse(document.contains("Secret"), document);
        assertEquals(0, ContributionRegistry.scanFallbacks());
    }

    /** The scan keys that let the class in keep its fragment: the most precise one wins (rules 1 to 5 of §3.1.1). */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "mp.openapi.scan.packages | fixture        | mp.openapi.scan.exclude.packages | fixture.other",
        "mp.openapi.scan.packages | fixture.hidden | mp.openapi.scan.exclude.packages | fixture",
        "mp.openapi.scan.classes  | fixture.hidden.Admin | mp.openapi.scan.exclude.packages | fixture.hidden"
    })
    void theScanKeysKeepTheFragmentOfAClassTheyInclude(String include, String included, String exclude,
            String excluded) {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");
        GrimmConfig config = GrimmConfig.fromMap(Map.of(include, included, exclude, excluded));

        OpenAPI model = new ModelBuilder().build(config, List.of(hiddenAdmin()));

        assertNotNull(model.getPaths().getPathItem("/admin"));
        assertNotNull(model.getComponents().getSchemas().get("Secret"));
    }

    /** A resource with a compile-time fragment that holds a path and the schema of its answer. */
    private static Class<?> hiddenAdmin() {
        return new ContributionFixtures().resourceWithCompanion("fixture.hidden.Admin", null, """
                {"paths":{"/admin":{"get":{"operationId":"admin","responses":{"200":{"description":"OK","content":
                {"application/json":{"schema":{"$ref":"#/components/schemas/Secret"}}}}}}}},
                "components":{"schemas":{"Secret":{"type":"object"}}}}""");
    }

    /**
     * MP OpenAPI 4.1 §5.4, "Context root behavior": a global server and a path item must resolve to the absolute URL
     * of the path. The resources of an {@code @ApplicationPath("api/")} application are served under {@code /api},
     * so the paths the annotations describe, scanned or from a compile-time fragment, start with it; the paths of a
     * model reader are the application's own and stay as written (BUG-20261123-49).
     */
    @Test
    void theApplicationPathPrefixesThePathsOfTheAnnotations() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");
        ContributionRegistry.resetForTests();
        Class<?> fragmented = new ContributionFixtures().resourceWithCompanion("fixture.PrefixedFragment", null,
                "{\"paths\":{\"/generated\":{\"get\":{\"operationId\":\"fromFragment\"}}}}");
        GrimmConfig config = GrimmConfig.fromMap(Map.of("mp.openapi.model.reader", BlankInfoReader.class.getName()));

        OpenAPI model = new ModelBuilder().build(config, List.of(ApiApplication.class, PetResource.class, fragmented));

        assertEquals(List.of("/api/generated", "/api/pets/{id}", "/from-reader"),
                model.getPaths().getPathItems().keySet().stream().sorted().toList());
        assertNull(model.getPaths().getPathItem("/pets/{id}"));
    }

    /** {@code @ApplicationPath("/")}: the paths stay as the resources declare them, as in every TCK application. */
    @Test
    void aRootApplicationPathLeavesThePathsAsTheyAre() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");

        OpenAPI model = new ModelBuilder().build(GrimmConfig.defaults(), List.of(RootApplication.class, PetResource.class));

        assertEquals(List.of("/pets/{id}"), List.copyOf(model.getPaths().getPathItems().keySet()));
    }

    /**
     * MP OpenAPI 4.1 §5.4: the path of the server the resources are served under, when the runtime says it. What it
     * adds in front of the {@code @ApplicationPath} is a context root, which the specification wants in the servers;
     * a path that replaces the {@code @ApplicationPath} takes it out of the document (BUG-20261205-41).
     */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
        "/v2,       /pets/{id},     /v2",
        "/shop/api, /api/pets/{id}, /shop",
        "/shopapi,  /pets/{id},     /shopapi",
        "/api,      /api/pets/{id}, none",
        "/,         /pets/{id},     none",
        "none,      /api/pets/{id}, none"
    })
    void thePathTheResourcesAreServedUnderIsInTheServerAndThePath(String servedUnder, String path, String server) {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "info: {}\n");

        OpenAPI model = new ModelBuilder().build(GrimmConfig.defaults(),
                List.of(ApiApplication.class, PetResource.class), servedUnder);

        assertEquals(List.of(path), List.copyOf(model.getPaths().getPathItems().keySet()));
        assertEquals(server == null ? List.of() : List.of(server), serverUrls(model));
    }

    /** The servers the application declares are kept: their URLs hold the context root already. */
    @Test
    void theDeclaredServersWinOverTheContextRoot() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "servers:\n  - url: https://api.example.com/v2\n");
        GrimmConfig configured = GrimmConfig.fromMap(Map.of("mp.openapi.servers", "https://example.org/v2"));
        List<Class<?>> classes = List.of(PetResource.class);

        assertEquals(List.of("https://api.example.com/v2"),
                serverUrls(new ModelBuilder().build(GrimmConfig.defaults(), classes, "/v2")));
        assertEquals(List.of("https://example.org/v2"),
                serverUrls(new ModelBuilder().build(configured, classes, "/v2")));
    }

    /** A document the application wrote whole has the paths it wrote, and no server that would move them. */
    @Test
    void aDocumentWithoutAnnotatedPathsGetsNoServer() {
        StaticFileReader.setExplicitDocument(STATIC_FILE, "paths:\n  /v2/pets:\n    get:\n      operationId: list\n");
        GrimmConfig config = GrimmConfig.fromMap(Map.of("mp.openapi.scan.disable", "true"));

        OpenAPI model = new ModelBuilder().build(config, List.of(PetResource.class), "/v2");

        assertEquals(List.of("/v2/pets"), List.copyOf(model.getPaths().getPathItems().keySet()));
        assertEquals(List.of(), serverUrls(model));
    }

    private static List<String> serverUrls(OpenAPI model) {
        return model.getServers() == null ? List.of() : model.getServers().stream().map(Server::getUrl).toList();
    }
}

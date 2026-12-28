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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnownExtensionsTest {

    private static final Path EXTENSIONS = Path.of("..", "vidocq-runtime-extensions");

    /** {@code -Dextensions=a,b}, {@code --extension a,b} and {@code extension add a,b} read a list the same way (#779). */
    @Test
    void splitIdsReadsACommaSeparatedListBlanksDropped() {
        assertEquals(List.of("rest-cassini", "health-knock"), KnownExtensions.splitIds(" rest-cassini, ,health-knock,"));
        assertEquals(List.of("io.acme:acme-ext"), KnownExtensions.splitIds("io.acme:acme-ext"));
        assertEquals(List.of(), KnownExtensions.splitIds(null));
        assertEquals(List.of(), KnownExtensions.splitIds(" "));
    }

    @Test
    void catalogIsNonEmptyAndWellFormed() {
        assertFalse(KnownExtensions.catalog().isEmpty());
        for (RegistryEntry e : KnownExtensions.catalog()) {
            assertFalse(e.id().isBlank());
            assertTrue(e.groupId().startsWith("io.vidocq.runtime"));
            assertTrue(e.artifactId().startsWith("vidocq-runtime-"));
            assertTrue(e.artifactId().endsWith("-extension"));
        }
    }

    @Test
    void resolvesKnownShortIdToCategorySpecificGroupId() {
        ExtensionCoordinate c = KnownExtensions.resolve("health-knock");
        assertEquals("io.vidocq.runtime.extensions.microprofile", c.groupId());
        assertEquals("vidocq-runtime-knock-health-extension", c.artifactId());
    }

    @Test
    void knowsTheHeisenbergFaultToleranceExtension() {
        // Wired into the runtime by the MicroProfile 7.1 certification PR (#19) —
        // the catalog must expose it to `extension list/add` and `create -x`.
        ExtensionCoordinate c = KnownExtensions.resolve("fault-tolerance-heisenberg");
        assertEquals("io.vidocq.runtime.extensions.microprofile", c.groupId());
        assertEquals("vidocq-runtime-heisenberg-fault-tolerance-extension", c.artifactId());
        assertTrue(KnownExtensions.isKnown("fault-tolerance-heisenberg"));
    }

    @Test
    void ravelConfigShipsACodegenBundle() {
        // ravel#21: without Ravel's extension on the processor path, every
        // @Inject @ConfigProperty point fails the compilation as unsatisfied.
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                        "io.vidocq.runtime.extensions.microprofile",
                        "vidocq-runtime-ravel-config-extension-codegen")),
                KnownExtensions.codegenBundle("config-ravel"));
    }

    @Test
    void cyranoRestClientShipsACodegenBundle() {
        // BUG-20261008-01: without Cyrano's extension on the processor path, no
        // @RestClient bean exists and every @Inject @RestClient point is unsatisfied.
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                        "io.vidocq.runtime.extensions.microprofile",
                        "vidocq-runtime-cyrano-rest-client-extension-codegen")),
                KnownExtensions.codegenBundle("rest-client-cyrano"));
    }

    @Test
    void humboldtTelemetryShipsACodegenBundle() {
        // BUG-20261113-02 (Vidocq/vidocq#546): without Humboldt's extension on the processor path, the @SpanBinding
        // of a @WithSpan method is not frozen at build, and nothing binds the interceptor once the container no
        // longer runs the extensions again at start.
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                        "io.vidocq.runtime.extensions.microprofile",
                        "vidocq-runtime-humboldt-telemetry-extension-codegen")),
                KnownExtensions.codegenBundle("telemetry-humboldt"));
    }

    @Test
    void foyServletShipsACodegenBundle() {
        // Without Foy's extensions on the processor path, @WebServlet classes are no beans and the
        // session context is never registered (the runtime skips extensions the processor ran).
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                        "io.vidocq.runtime.extensions.jakartaee.web",
                        "vidocq-runtime-foy-servlet-extension-codegen")),
                KnownExtensions.codegenBundle("servlet-foy"));
        assertEquals("vidocq-runtime-foy-servlet-extension", KnownExtensions.resolve("servlet-foy").artifactId());
    }

    /**
     * BUG-20261204-70: a servlet reads the Servlet API, and the {@code $$FoyComponent} Foy's processor generates for it
     * reads Foy's SPI. The extension re-exports {@code io.vidocq.foy.api}, which gives both (Vidocq/vidocq#1241), so
     * the application requires the extension alone.
     */
    @Test
    void foyServletReExportsTheApiAServletAndItsGeneratedComponentUse() {
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.web.foy"),
                KnownExtensions.moduleDirectives("servlet-foy"));
    }

    /** BUG-20261204-72: an endpoint and a {@code @WebListener} go together, so the Servlet extension comes along. */
    @Test
    void foyWebsocketComesWithTheServletExtension() {
        assertEquals(List.of("servlet-foy", "websocket-foy"), KnownExtensions.withRequired(List.of("websocket-foy")));
    }

    /** BUG-20261204-72, -76: the tag library brings the pages, which bring servlets and the Expression Language. */
    @Test
    void anExtensionBringsOthersTransitively() {
        assertEquals(Set.of("servlet-foy"), KnownExtensions.brought(List.of("websocket-foy")));
        assertEquals(Set.of("pages-ibarra", "servlet-foy", "el-peano"), KnownExtensions.brought(List.of("jstl-bodoni")));
        assertEquals(Set.of(), KnownExtensions.brought(List.of("rest-cassini", "com.acme:acme-extension")));
    }

    /**
     * BUG-20261210-144: Swagger UI shows the document {@code openapi-grimm} serves at {@code /openapi}. Alone, it
     * served its page and a 404 for the document, and the startup report said nothing.
     */
    @Test
    void swaggerUiComesWithTheOpenApiDocument() {
        assertEquals(List.of("config-ravel", "openapi-grimm", "openapi-ui-grimm"),
                KnownExtensions.withRequired(List.of("openapi-ui-grimm")));
        assertEquals(Set.of("openapi-grimm"), KnownExtensions.brought(List.of("openapi-ui-grimm")));
    }

    /**
     * BUG-20261210-145: MicroProfile JWT checks the bearer token of a request to a Jakarta REST resource, and Vidocq's
     * Jakarta REST is Cassini. Alone, it was added without the resources it protects.
     */
    @Test
    void jwtComesWithTheRestExtension() {
        assertEquals(List.of("config-ravel", "rest-cassini", "jwt-cervantes"),
                KnownExtensions.withRequired(List.of("jwt-cervantes")));
        assertEquals(Set.of("rest-cassini"), KnownExtensions.brought(List.of("jwt-cervantes")));
    }

    /** vidocq#232: the module compiles its pages into itself, so it requires the Ibarra and Peano APIs directly. */
    @Test
    void ibarraPagesRequiresTheApisItsCompiledPagesUse() {
        assertEquals("io.vidocq.runtime.extensions.jakartaee.web", KnownExtensions.resolve("pages-ibarra").groupId());
        assertEquals("vidocq-runtime-ibarra-pages-extension", KnownExtensions.resolve("pages-ibarra").artifactId());
        assertEquals(java.util.Optional.empty(), KnownExtensions.codegenBundle("pages-ibarra"));
        // The extension re-exports the Ibarra and Peano APIs (Vidocq/vidocq#1241).
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.web.ibarra"),
                KnownExtensions.moduleDirectives("pages-ibarra"));
    }

    /** vidocq#266: the pages read Bodoni's tag handlers, and the Ibarra and Peano APIs, themselves. */
    @Test
    void bodoniJstlRequiresTheModulesItsCompiledPagesUse() {
        assertEquals("vidocq-runtime-bodoni-jstl-extension", KnownExtensions.resolve("jstl-bodoni").artifactId());
        assertEquals(java.util.Optional.empty(), KnownExtensions.codegenBundle("jstl-bodoni"));
        // The extension re-exports Bodoni's tag handlers and the Ibarra and Peano APIs (Vidocq/vidocq#1241).
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.web.bodoni"),
                KnownExtensions.moduleDirectives("jstl-bodoni"));
    }

    /** vidocq#65: the endpoints of the application read the WebSocket API, and its bundle makes them beans. */
    @Test
    void foyWebsocketRequiresTheWebSocketApiItsEndpointsRead() {
        assertEquals("io.vidocq.runtime.extensions.jakartaee.web", KnownExtensions.resolve("websocket-foy").groupId());
        assertEquals("vidocq-runtime-foy-websocket-extension", KnownExtensions.resolve("websocket-foy").artifactId());
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                        "io.vidocq.runtime.extensions.jakartaee.web",
                        "vidocq-runtime-foy-websocket-extension-codegen")),
                KnownExtensions.codegenBundle("websocket-foy"));
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.web.websocket",
                        "requires jakarta.websocket"),
                KnownExtensions.moduleDirectives("websocket-foy"));
    }

    /** vidocq#297: the java: namespace needs no codegen and no directive beyond its module. */
    @Test
    void namingIsAWebExtensionWithoutCodegen() {
        assertEquals("io.vidocq.runtime.extensions.jakartaee.web", KnownExtensions.resolve("naming").groupId());
        assertEquals("vidocq-runtime-naming-extension", KnownExtensions.resolve("naming").artifactId());
        assertEquals(java.util.Optional.empty(), KnownExtensions.codegenBundle("naming"));
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.web.naming"),
                KnownExtensions.moduleDirectives("naming"));
    }

    @Test
    void peanoElShipsItsAccessorCodegenBundle() {
        assertEquals("io.vidocq.runtime.extensions.jakartaee.core",KnownExtensions.resolve("el-peano").groupId());
        assertEquals("vidocq-runtime-peano-el-extension",KnownExtensions.resolve("el-peano").artifactId());
        assertEquals(java.util.Optional.of(new ExtensionCoordinate(
                "io.vidocq.runtime.extensions.jakartaee.core","vidocq-runtime-peano-el-extension-codegen")),
                KnownExtensions.codegenBundle("el-peano"));
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.core.peano"),
                KnownExtensions.moduleDirectives("el-peano"));
    }

    @Test
    void shortIdLookupIsCaseInsensitive() {
        assertTrue(KnownExtensions.byId("Knock-Health").isPresent());
        assertTrue(KnownExtensions.isKnown("CASSINI-REST"));
    }

    @Test
    void resolvesExplicitGav() {
        ExtensionCoordinate c = KnownExtensions.resolve("com.acme:my-ext");
        assertEquals("com.acme", c.groupId());
        assertEquals("my-ext", c.artifactId());
    }

    /**
     * BUG-20261024-04: no Vidocq extension lives under the {@code io.vidocq.runtime} groupId, so the former naming
     * convention for an unknown id always wrote a coordinate that does not exist.
     */
    @Test
    void rejectsAnUnknownShortIdAndNamesTheClosestOnes() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> KnownExtensions.resolve("mansart-persistence"));

        assertEquals("not in the Vidocq catalog. Did you mean: data-mansart, persistence-noether, pool-mansart,"
                + " transactions-mansart? An extension outside the catalog is added as groupId:artifactId.",
                e.getMessage());
        assertFalse(KnownExtensions.isKnown("mansart-persistence"));
    }

    @Test
    void anUnknownShortIdWithNothingCloseOnlySaysHowToAddAnyExtension() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> KnownExtensions.resolve("zzz"));

        assertEquals("not in the Vidocq catalog. An extension outside the catalog is added as groupId:artifactId.",
                e.getMessage());
    }

    /** The Flyway extension was removed: its ids, current and former, name what to add instead. */
    @Test
    void theIdsOfTheRemovedFlywayExtensionNameVdsmlt() {
        for (String removed : List.of("migration-flyway", "flyway-migration")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> KnownExtensions.resolve(removed));

            assertTrue(e.getMessage().startsWith("not in the Vidocq catalog. Did you mean: "), e.getMessage());
            assertTrue(e.getMessage().contains("migration-vdsmlt"), e.getMessage());
            assertFalse(KnownExtensions.isKnown(removed));
        }
    }

    @Test
    void aTypoInAShortIdNamesTheIdItWasMeantToBe() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> KnownExtensions.resolve("knock-helth"));

        assertTrue(e.getMessage().contains("Did you mean: health-knock?"), e.getMessage());
    }

    /** BUG-20261024-03: data-mansart is Jakarta Data, not Jakarta Persistence. */
    @Test
    void mansartDataIsDescribedAsJakartaData() {
        assertEquals("Jakarta Data 1.0 repositories", KnownExtensions.byId("data-mansart").orElseThrow().description());
    }

    @Test
    void rejectsBlankId() {
        assertThrows(IllegalArgumentException.class, () -> KnownExtensions.resolve("  "));
    }

    /** Extensions only {@code vidocq:dev} adds: never something to declare in a pom. */
    private static final Set<String> DEV_ONLY = Set.of("vidocq-runtime-devconsole-extension");

    @Test
    void catalogCoversEveryPublishedExtensionOfTheReactor() throws IOException {
        Path extensions = Path.of("..", "vidocq-runtime-extensions");
        Set<String> published = new TreeSet<>();
        try (var groups = Files.list(extensions)) {
            for (var group : groups.filter(Files::isDirectory).toList()) {
                Path groupPom = group.resolve("pom.xml");
                if (!Files.isRegularFile(groupPom)) {
                    continue;
                }
                String modules = Files.readString(groupPom);
                try (var children = Files.list(group)) {
                    for (var module : children.toList()) {
                        String name = module.getFileName().toString();
                        Path pom = module.resolve("pom.xml");
                        if (name.endsWith("-extension") && modules.contains("<module>" + name + "</module>")
                                && Files.isRegularFile(pom)
                                && !Files.readString(pom).contains("<maven.deploy.skip>true")
                                && !DEV_ONLY.contains(name)) {
                            published.add(name);
                        }
                    }
                }
            }
        }
        Set<String> catalog = new TreeSet<>();
        KnownExtensions.catalog().forEach(e -> catalog.add(e.coordinate().artifactId()));

        assertFalse(published.isEmpty(), "no extension module found under " + extensions.toAbsolutePath());
        Set<String> missing = new TreeSet<>(published);
        missing.removeAll(catalog);
        assertTrue(missing.isEmpty(), "published extensions without a " + KnownExtensions.DESCRIPTOR + ": " + missing);
    }

    /** BUG-20261024-04: a module directory its group's pom does not list is neither built nor published. */
    @Test
    void everyExtensionModuleDirectoryIsInTheReactor() throws IOException {
        Set<String> orphans = new TreeSet<>();
        try (var groups = Files.list(EXTENSIONS)) {
            for (var group : groups.filter(g -> Files.isRegularFile(g.resolve("pom.xml"))).toList()) {
                String modules = Files.readString(group.resolve("pom.xml"));
                try (var children = Files.list(group)) {
                    children.filter(m -> Files.isRegularFile(m.resolve("pom.xml")))
                            .map(m -> m.getFileName().toString())
                            .filter(name -> !modules.contains("<module>" + name + "</module>"))
                            .forEach(orphans::add);
                }
            }
        }
        assertTrue(orphans.isEmpty(), "module directories outside the reactor: " + orphans);
    }

    /**
     * BUG-20261024-05: an application declares a published extension, its codegen bundle or its {@code -dev}
     * module without a version, so the runtime parent manages each of them.
     */
    @Test
    void theRuntimeParentManagesEveryPublishedExtensionModule() throws IOException {
        String parent = Files.readString(Path.of("..", "pom.xml"));
        String managed = parent.substring(parent.indexOf("<dependencyManagement>"),
                parent.indexOf("</dependencyManagement>"));
        Set<String> unmanaged = new TreeSet<>();
        for (String module : publishedModules()) {
            if (module.matches(".*-extension(-codegen|-dev)?")
                    && !managed.contains("<artifactId>" + module + "</artifactId>")) {
                unmanaged.add(module);
            }
        }
        assertTrue(unmanaged.isEmpty(), "published modules the runtime parent does not manage: " + unmanaged);
    }

    /** BUG-20261024-04: an extension whose codegen bundle its descriptor omits is added without it. */
    @Test
    void everyExtensionDeclaresItsCodegenSibling() throws IOException {
        Set<String> modules = publishedModules();
        for (RegistryEntry e : KnownExtensions.catalog()) {
            String sibling = e.coordinate().artifactId() + "-codegen";
            if (modules.contains(sibling)) {
                assertEquals(sibling, KnownExtensions.codegenBundle(e.id()).map(ExtensionCoordinate::artifactId)
                        .orElse(null), e.id() + " does not declare its codegen bundle");
            }
        }
    }

    /** The reactor modules under {@link #EXTENSIONS} a release deploys. */
    private static Set<String> publishedModules() throws IOException {
        Set<String> published = new TreeSet<>();
        try (var groups = Files.list(EXTENSIONS)) {
            for (var group : groups.filter(g -> Files.isRegularFile(g.resolve("pom.xml"))).toList()) {
                String modules = Files.readString(group.resolve("pom.xml"));
                try (var children = Files.list(group)) {
                    for (var module : children.toList()) {
                        String name = module.getFileName().toString();
                        Path pom = module.resolve("pom.xml");
                        if (modules.contains("<module>" + name + "</module>") && Files.isRegularFile(pom)
                                && !Files.readString(pom).contains("<maven.deploy.skip>true")) {
                            published.add(name);
                        }
                    }
                }
            }
        }
        return published;
    }

    @Test
    void everyCatalogEntryNamesItsModule() {
        for (RegistryEntry e : KnownExtensions.catalog()) {
            assertTrue(KnownExtensions.moduleName(e.id()).isPresent(), e.id() + " has no module name");
        }
    }

    /** vidocq#314: the catalog is built from the extensions' descriptors, so it has no hand-picked order. */
    @Test
    void catalogIsSortedById() {
        List<String> ids = KnownExtensions.catalog().stream().map(RegistryEntry::id).toList();
        assertEquals(ids.stream().sorted().toList(), ids);
    }

    @Test
    void noExtensionAsksForJavaCompiler() {
        // Generated code carries @Generated as a comment (Vidocq/vidocq#1241): an application reads no java.compiler.
        for (RegistryEntry entry : KnownExtensions.catalog()) {
            assertTrue(KnownExtensions.moduleRequiresStatic(entry.id()).isEmpty(), entry.id());
            assertFalse(KnownExtensions.moduleDirectives(entry.id()).stream()
                    .anyMatch(d -> d.contains("java.compiler")), entry.id());
        }
    }

    @Test
    void noExtensionOpensAPackageOfTheApplication() {
        // What the extensions reach in an application is generated at build (Vidocq/vidocq#1241): the only opens an
        // extension asks for is a resource package it reads, a folder of files and not a package of classes.
        for (RegistryEntry entry : KnownExtensions.catalog()) {
            List<String> resources = KnownExtensions.resourcePackagesToOpen(entry.id()).stream()
                    .map(p -> "opens " + p).toList();
            assertEquals(List.of(), KnownExtensions.moduleDirectives(entry.id()).stream()
                    .filter(d -> d.startsWith("opens ") && !resources.contains(d)).toList(), entry.id());
        }
    }

    @Test
    void cassiniRestNeedsWhatItsResourcesUse() {
        List<String> directives = KnownExtensions.moduleDirectives("rest-cassini");

        // The extension gives CDI, Inject, Jakarta REST and JSON-B through its requires transitive (Vidocq/vidocq#1241).
        assertEquals(List.of("requires io.vidocq.runtime.extensions.jakartaee.core.cassini"), directives);
        assertEquals(List.of("requires io.vidocq.runtime.extensions.microprofile.knock"),
                KnownExtensions.moduleDirectives("health-knock"));
        assertEquals(List.of(), KnownExtensions.moduleDirectives("com.acme:unknown"));
    }

    @Test
    void moduleNamesMatchTheReactorModuleInfos() throws IOException {
        Path extensions = Path.of("..", "vidocq-runtime-extensions");
        for (RegistryEntry e : KnownExtensions.catalog()) {
            String artifact = e.coordinate().artifactId();
            Path found;
            try (var walk = Files.walk(extensions, 2)) {
                found = walk.filter(p -> p.getFileName().toString().equals(artifact)).findFirst().orElseThrow();
            }
            Path moduleInfo;
            try (var walk = Files.walk(found.resolve("src/main"))) {
                moduleInfo = walk.filter(p -> p.getFileName().toString().equals("module-info.java")).findFirst().orElseThrow();
            }
            String src = Files.readString(moduleInfo);
            assertTrue(src.matches("(?s).*\\bmodule\\s+" + KnownExtensions.moduleName(e.id()).orElseThrow().replace(".", "\\.") + "\\s*\\{.*"),
                    e.id() + ": module name differs from " + moduleInfo);
        }
    }

    /** Vidocq/vidocq#353: {@code vidocq extension list --available} shows the catalog by family. */
    @Test
    void theCatalogIsGroupedByFamilyInTheOrderOfTheFamilies() {
        var byFamily = KnownExtensions.catalogByFamily();

        assertEquals(List.of(ExtensionFamily.values()), List.copyOf(byFamily.keySet()));
        assertEquals(KnownExtensions.catalog().size(), byFamily.values().stream().mapToInt(List::size).sum());
        assertTrue(byFamily.get(ExtensionFamily.MICROPROFILE).stream().anyMatch(e -> e.id().equals("health-knock")));
        assertTrue(byFamily.get(ExtensionFamily.DATA).stream().anyMatch(e -> e.id().equals("data-mansart")));
        assertTrue(byFamily.get(ExtensionFamily.WEB).stream().anyMatch(e -> e.id().equals("webserver-chappe")));
        assertTrue(byFamily.get(ExtensionFamily.JAKARTA_EE).stream().anyMatch(e -> e.id().equals("rest-cassini")));
    }

    @Test
    void aFamilyIsReadFromItsDescriptorId() {
        assertEquals(ExtensionFamily.JAKARTA_EE, ExtensionFamily.of("jakarta-ee"));
        assertEquals("MicroProfile", ExtensionFamily.MICROPROFILE.title());
        var e = assertThrows(IllegalArgumentException.class, () -> ExtensionFamily.of("tools"));
        assertEquals("unknown extension family 'tools': one of jakarta-ee, microprofile, data, web", e.getMessage());
    }

    /** Telemetry with the JDBC pool brings the glue that turns statements into spans (BUG-20261030-25). */
    @Test
    void theJdbcSpansGlueGoesWithTelemetryAndThePool() {
        assertEquals(List.of("jdbc-telemetry"),
                KnownExtensions.companions(Set.of("telemetry-humboldt", "pool-mansart", "rest-cassini")));
        assertEquals(List.of(), KnownExtensions.companions(Set.of("telemetry-humboldt")));
        assertEquals(List.of(), KnownExtensions.companions(
                Set.of("telemetry-humboldt", "pool-mansart", "jdbc-telemetry")));
    }
}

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
package io.vidocq.microprofile.grimm.processor;

import io.vidocq.microprofile.grimm.internal.OpenApiSerializers;
import io.vidocq.microprofile.grimm.internal.config.GrimmConfig;
import io.vidocq.microprofile.grimm.internal.scanner.AnnotationScanner;
import io.vidocq.microprofile.grimm.internal.serialization.JsonDeserializer;
import io.vidocq.microprofile.grimm.spi.gen.OpenApiContribution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Golden oracle for CG-06: a fixture compiled WITH grimm-processor must produce a
 * {@code $$GrimmModel} fragment <strong>identical</strong> to what the runtime
 * {@link AnnotationScanner} derives for the same class — the scan IS the behavioural
 * reference; any divergence is a processor bug. Comparison is done on the canonical
 * JSON serialization of both models (same serializer, same code path).
 */
class GrimmModelProcessorOracleTest {

    @TempDir
    Path tempDir;

    private record Compilation(URLClassLoader loader, File outputDir) {
    }

    private Compilation compile(File... sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        File outputDir = Files.createDirectories(tempDir.resolve("classes-" + System.nanoTime())).toFile();
        List<File> cpFiles = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator, -1)) {
            if (!entry.isBlank()) cpFiles.add(new File(entry));
        }
        ClassLoader cl = getClass().getClassLoader();
        while (cl != null) {
            if (cl instanceof URLClassLoader ucl) {
                for (java.net.URL url : ucl.getURLs()) {
                    if ("file".equals(url.getProtocol())) cpFiles.add(new File(url.toURI()));
                }
            }
            cl = cl.getParent();
        }
        ModuleLayer layer = getClass().getModule().getLayer();
        if (layer != null) {
            layer.configuration().modules().forEach(rm -> rm.reference().location().ifPresent(uri -> {
                if ("file".equals(uri.getScheme())) cpFiles.add(new File(uri));
            }));
        }
        List<File> dedupCp = cpFiles.stream().distinct().filter(File::exists).toList();

        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        StandardJavaFileManager fm = compiler.getStandardFileManager(diags, Locale.ROOT, null);
        fm.setLocation(StandardLocation.CLASS_OUTPUT, List.of(outputDir));
        fm.setLocation(StandardLocation.CLASS_PATH, dedupCp);
        fm.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, dedupCp);
        boolean ok = compiler.getTask(null, fm, diags, List.of("--release", "25", "-proc:full"),
                null, fm.getJavaFileObjects(sources)).call();
        if (!ok) {
            StringBuilder sb = new StringBuilder("Compilation failed:\n");
            diags.getDiagnostics().forEach(d -> sb.append(d.getKind()).append(": ")
                    .append(d.getMessage(Locale.ROOT)).append('\n'));
            fail(sb.toString());
        }
        fm.close();
        return new Compilation(new URLClassLoader(
                new java.net.URL[] { outputDir.toURI().toURL() }, getClass().getClassLoader()), outputDir);
    }

    private File writeSource(String relativePath, String content) throws Exception {
        Path file = tempDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file.toFile();
    }

    /** Compares the companion fragment with the runtime scan, canonical JSON form. */
    private void assertFragmentMatchesScan(Compilation compilation, String resourceFqn) throws Exception {
        Class<?> resource = compilation.loader().loadClass(resourceFqn);
        OpenApiContribution contribution = (OpenApiContribution) compilation.loader()
                .loadClass(resourceFqn + "$$GrimmModel").getDeclaredConstructor().newInstance();
        assertEquals(resource, contribution.resourceClass());

        String oracle = canonical(scanJson(compilation, resourceFqn));
        String fragment = canonical(contribution.openApiJson());

        assertEquals(oracle, fragment,
                "Compile-time fragment diverges from the runtime scan for " + resourceFqn);
    }

    /** The runtime scan of the compiled class — the oracle — as JSON. */
    private static String scanJson(Compilation compilation, String resourceFqn) throws Exception {
        Class<?> resource = compilation.loader().loadClass(resourceFqn);
        var scanner = new AnnotationScanner(GrimmConfig.defaults().scan());
        return OpenApiSerializers.toJson(scanner.scanClasses(List.of(resource)));
    }

    /**
     * Canonical form: same deserializer/serializer pair on both sides, path items
     * re-inserted in alphabetical order (path order in an OpenAPI document carries no
     * semantics — the scan follows reflection order, the processor follows source order).
     */
    private static String canonical(String json) {
        var model = new JsonDeserializer().deserialize(json);
        if (model.getPaths() != null && model.getPaths().getPathItems() != null) {
            var sorted = new java.util.TreeMap<>(model.getPaths().getPathItems());
            var paths = org.eclipse.microprofile.openapi.OASFactory
                    .createObject(org.eclipse.microprofile.openapi.models.Paths.class);
            sorted.forEach(paths::addPathItem);
            model.setPaths(paths);
        }
        return OpenApiSerializers.toJson(model);
    }

    // ------------------------------------------------------------------
    // Oracle fixtures (M1 subset)
    // ------------------------------------------------------------------

    /**
     * Maven's javac leaves the thread context class loader on its own class loader, which does not see the
     * processor path: the MicroProfile OpenAPI API looks its {@code OASFactoryResolver} up through that loader,
     * and the processor failed on every class with "No OASFactoryResolver implementation found!", leaving them
     * to the run-time scan (vidocq-workspace#38).
     */
    @Test
    void aContextLoaderThatCannotSeeGrimmCoreStillGetsTheFragment() throws Exception {
        File source = writeSource("t/EchoResource.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.Produces;

                @Path("/echo")
                public class EchoResource {

                    @GET
                    @Produces("text/plain")
                    public String get() {
                        return "echo";
                    }
                }
                """);
        // The API keeps the resolver it found: forget it, so that this compilation looks it up again.
        org.eclipse.microprofile.openapi.spi.OASFactoryResolver.setInstance(null);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(ClassLoader.getPlatformClassLoader());
        Compilation compilation;
        try {
            compilation = compile(source);
        } finally {
            thread.setContextClassLoader(previous);
        }
        assertFragmentMatchesScan(compilation, "t.EchoResource");
    }

    @Test
    void simpleGetResource_matchesScan() throws Exception {
        var compilation = compile(writeSource("t/PingResource.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.PathParam;
                import jakarta.ws.rs.Produces;

                @Path("/ping")
                public class PingResource {

                    @GET
                    @Path("/{id}")
                    @Produces("text/plain")
                    public String get(@PathParam("id") String id) {
                        return id;
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.PingResource");
    }

    @Test
    void contextParameters_matchScan() throws Exception {
        var compilation = compile(writeSource("t/TaskResource.java", """
                package t;
                import jakarta.ws.rs.DELETE;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.HeaderParam;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.PathParam;
                import jakarta.ws.rs.Produces;
                import jakarta.ws.rs.core.Context;
                import jakarta.ws.rs.core.HttpHeaders;
                import jakarta.ws.rs.core.UriInfo;

                @Path("/tasks")
                @Produces("text/plain")
                public class TaskResource {

                    @GET
                    public String list(@HeaderParam(HttpHeaders.AUTHORIZATION) String authz,
                                       @Context UriInfo uriInfo) {
                        return "";
                    }

                    @DELETE
                    @Path("/{id}")
                    public void remove(@PathParam("id") long id, @Context HttpHeaders headers) {
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.TaskResource");
    }

    /**
     * A method returning a JAX-RS {@code Response} is generated at build (the first non-scalar shape): its entity is
     * an opaque object, with no getter scan and no {@code Response}/{@code URI}/{@code Locale}/{@code MediaType}
     * component (vidocq-workspace#40, item 4).
     */
    @Test
    void responseReturnType_isGeneratedAsOpaqueObject_withoutComponents() throws Exception {
        var compilation = compile(writeSource("t/ReplyResource.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.PathParam;
                import jakarta.ws.rs.Produces;
                import jakarta.ws.rs.core.Response;

                @Path("/replies")
                @Produces("application/json")
                public class ReplyResource {

                    @GET
                    @Path("/{id}")
                    public Response get(@PathParam("id") long id) {
                        return Response.ok().build();
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.ReplyResource");

        OpenApiContribution contribution = (OpenApiContribution) compilation.loader()
                .loadClass("t.ReplyResource$$GrimmModel").getDeclaredConstructor().newInstance();
        var model = new JsonDeserializer().deserialize(contribution.openApiJson());
        assertTrue(model.getComponents() == null || model.getComponents().getSchemas() == null
                || model.getComponents().getSchemas().isEmpty(),
                () -> "stray components: " + model.getComponents().getSchemas().keySet());
        var schema = model.getPaths().getPathItem("/replies/{id}").getGET().getResponses()
                .getAPIResponse("200").getContent().getMediaType("application/json").getSchema();
        assertEquals(List.of(org.eclipse.microprofile.openapi.models.media.Schema.SchemaType.OBJECT), schema.getType());
    }

    @Test
    void multiVerbsParamsAndScalars_matchScan() throws Exception {
        var compilation = compile(writeSource("t/CrudResource.java", """
                package t;
                import jakarta.ws.rs.DELETE;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.HeaderParam;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.PathParam;
                import jakarta.ws.rs.Produces;
                import jakarta.ws.rs.QueryParam;

                @Path("items")
                @Produces("application/json")
                public class CrudResource {

                    @GET
                    public long count(@QueryParam("filter") String filter,
                                      @HeaderParam("X-Trace") String trace) {
                        return 0L;
                    }

                    @GET
                    @Path("/{id}")
                    public boolean exists(@PathParam("id") int id) {
                        return false;
                    }

                    @DELETE
                    @Path("/{id}")
                    public void remove(@PathParam("id") long id) {
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.CrudResource");
    }

    @Test
    void noProducesVoidReturn_matchesScan() throws Exception {
        var compilation = compile(writeSource("t/Bare.java", """
                package t;
                import jakarta.ws.rs.POST;
                import jakarta.ws.rs.Path;

                @Path("/bare")
                public class Bare {

                    @POST
                    public void touch() {
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.Bare");
    }

    // ------------------------------------------------------------------
    // Safety valve — runtime scan keeps these classes
    // ------------------------------------------------------------------

    private void assertSkipped(Compilation compilation, String resourceFqn) {
        assertThrows(ClassNotFoundException.class,
                () -> compilation.loader().loadClass(resourceFqn + "$$GrimmModel"));
    }

    @Test
    void valve_mpOpenApiAnnotation() throws Exception {
        var compilation = compile(writeSource("t/Annotated.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import org.eclipse.microprofile.openapi.annotations.Operation;

                @Path("/annotated")
                public class Annotated {
                    @GET
                    @Operation(summary = "custom")
                    public String get() { return ""; }
                }
                """));
        assertSkipped(compilation, "t.Annotated");
    }

    @Test
    void valve_pojoReturnType() throws Exception {
        var compilation = compile(
                writeSource("t/Pojo.java", """
                        package t;
                        public class Pojo { public String name; }
                        """),
                writeSource("t/PojoResource.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        import jakarta.ws.rs.Produces;

                        @Path("/pojo")
                        public class PojoResource {
                            @GET
                            @Produces("application/json")
                            public Pojo get() { return new Pojo(); }
                        }
                        """));
        assertSkipped(compilation, "t.PojoResource");
    }

    @Test
    void valve_requestBody() throws Exception {
        var compilation = compile(writeSource("t/BodyResource.java", """
                package t;
                import jakarta.ws.rs.POST;
                import jakarta.ws.rs.Path;

                @Path("/body")
                public class BodyResource {
                    @POST
                    public void accept(String body) { }
                }
                """));
        assertSkipped(compilation, "t.BodyResource");
    }

    @Test
    void valve_subResourceLocator() throws Exception {
        var compilation = compile(
                writeSource("t/Sub.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        public class Sub {
                            @GET
                            public String read() { return ""; }
                        }
                        """),
                writeSource("t/Locator.java", """
                        package t;
                        import jakarta.ws.rs.Path;

                        @Path("/locator")
                        public class Locator {
                            @Path("/sub")
                            public Sub sub() { return new Sub(); }
                        }
                        """));
        assertSkipped(compilation, "t.Locator");
    }

    /**
     * BUG-20261004-03: the runtime scan derives schema facets from Bean Validation on a parameter
     * ({@code @Min(1)} gives {@code minimum: 1}); the processor does not, so it hands the class to
     * the scan. The constraint is a fixture of its own: the processor matches it by name.
     */
    @Test
    void valve_beanValidationOnParameter() throws Exception {
        var compilation = compile(
                writeSource("jakarta/validation/constraints/Min.java", """
                        package jakarta.validation.constraints;
                        import java.lang.annotation.Retention;
                        import java.lang.annotation.RetentionPolicy;

                        @Retention(RetentionPolicy.RUNTIME)
                        public @interface Min {
                            long value();
                            Class<?>[] groups() default {};
                        }
                        """),
                writeSource("t/Validated.java", """
                        package t;
                        import jakarta.validation.constraints.Min;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        import jakarta.ws.rs.PathParam;
                        import jakarta.ws.rs.Produces;

                        @Path("/validated")
                        public class Validated {
                            @GET
                            @Path("/{id}")
                            @Produces("text/plain")
                            public String get(@PathParam("id") @Min(1) long id) { return ""; }
                        }
                        """));
        assertTrue(scanJson(compilation, "t.Validated").contains("\"minimum\":1"),
                "the runtime scan applies @Min to the parameter schema");
        assertSkipped(compilation, "t.Validated");
    }

    /** BUG-20261004-03: the scan honours {@code javax.validation} too ({@code @NotNull}: required). */
    @Test
    void valve_javaxBeanValidationOnParameter() throws Exception {
        var compilation = compile(
                writeSource("javax/validation/constraints/NotNull.java", """
                        package javax.validation.constraints;
                        import java.lang.annotation.Retention;
                        import java.lang.annotation.RetentionPolicy;

                        @Retention(RetentionPolicy.RUNTIME)
                        public @interface NotNull {
                            Class<?>[] groups() default {};
                        }
                        """),
                writeSource("t/LegacyValidated.java", """
                        package t;
                        import javax.validation.constraints.NotNull;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        import jakarta.ws.rs.QueryParam;

                        @Path("/legacy")
                        public class LegacyValidated {
                            @GET
                            public void find(@QueryParam("q") @NotNull String q) { }
                        }
                        """));
        assertTrue(scanJson(compilation, "t.LegacyValidated").contains("\"required\":true"),
                "the runtime scan makes a @NotNull query parameter required");
        assertSkipped(compilation, "t.LegacyValidated");
    }

    @Test
    void everyScalarTypeAndVerb_matchesScan() throws Exception {
        var compilation = compile(writeSource("t/Scalars.java", """
                package t;
                import jakarta.ws.rs.HEAD;
                import jakarta.ws.rs.HeaderParam;
                import jakarta.ws.rs.OPTIONS;
                import jakarta.ws.rs.PATCH;
                import jakarta.ws.rs.PUT;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.PathParam;
                import jakarta.ws.rs.Produces;
                import jakarta.ws.rs.QueryParam;

                @Path("/scalars/")
                @Produces("application/json")
                public class Scalars {

                    @PUT
                    @Path("{b}")
                    public byte put(@PathParam("b") byte b, @QueryParam("s") short s,
                                    @QueryParam("f") float f, @QueryParam("d") double d,
                                    @QueryParam("c") char c) {
                        return b;
                    }

                    @PATCH
                    public Double patch(@QueryParam("z") Boolean z, @QueryParam("y") Byte y,
                                        @QueryParam("x") Short x, @QueryParam("w") Integer w,
                                        @HeaderParam("v") Long v, @HeaderParam("u") Float u) {
                        return 0d;
                    }

                    @HEAD
                    public void head() {
                    }

                    @OPTIONS
                    @Produces("text/plain")
                    public String options() {
                        return "o";
                    }

                    public String helper() {
                        return "not an operation";
                    }

                    public static String util() {
                        return "static";
                    }

                    private String hidden() {
                        return "private";
                    }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.Scalars");
    }

    /**
     * BUG-20261028-02: a method {@code @Path} keeps its trailing slash in the runtime scan
     * ({@code /a/b/}) and {@code @Path("/")} adds nothing ({@code /a}); the companion must
     * document the same templates.
     */
    @Test
    void methodPathSlashes_matchScan() throws Exception {
        var compilation = compile(writeSource("t/Slashes.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.POST;
                import jakarta.ws.rs.Path;

                @Path("/a/")
                public class Slashes {
                    @GET
                    @Path("b/")
                    public String trailing() { return ""; }

                    @POST
                    @Path("/")
                    public void root() { }
                }
                """));
        assertFragmentMatchesScan(compilation, "t.Slashes");
    }

    @Test
    void rootPathResourceInTheUnnamedPackage_matchesScan() throws Exception {
        var compilation = compile(writeSource("Root.java", """
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;
                import jakarta.ws.rs.Produces;

                @Path("/")
                public class Root {
                    @GET
                    @Path("hello")
                    @Produces("text/plain")
                    public String hello() { return "hi"; }

                    @GET
                    public int status() { return 1; }
                }
                """));
        assertFragmentMatchesScan(compilation, "Root");
    }

    @Test
    void valve_nestedGenericConsumesAndInterfaceResources() throws Exception {
        var compilation = compile(
                writeSource("t/Outer.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        public class Outer {
                            @Path("/nested")
                            public static class Nested {
                                @GET
                                public String get() { return ""; }
                            }
                        }
                        """),
                writeSource("t/Generic.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        @Path("/generic")
                        public class Generic<T> {
                            @GET
                            public String get() { return ""; }
                        }
                        """),
                writeSource("t/Consuming.java", """
                        package t;
                        import jakarta.ws.rs.Consumes;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        @Path("/consuming")
                        @Consumes("application/json")
                        public class Consuming {
                            @GET
                            public String get() { return ""; }
                        }
                        """),
                writeSource("t/Contract.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        @Path("/contract")
                        public interface Contract {
                            @GET
                            String get();
                        }
                        """));
        assertSkipped(compilation, "t.Outer$Nested");
        assertSkipped(compilation, "t.Generic");
        assertSkipped(compilation, "t.Consuming");
        assertSkipped(compilation, "t.Contract");
    }

    @Test
    void valve_verbsAndReturnTypesOutsideTheSubset() throws Exception {
        var compilation = compile(
                writeSource("t/FOO.java", """
                        package t;
                        import jakarta.ws.rs.HttpMethod;
                        import java.lang.annotation.Retention;
                        import java.lang.annotation.RetentionPolicy;
                        @HttpMethod("FOO")
                        @Retention(RetentionPolicy.RUNTIME)
                        public @interface FOO {
                        }
                        """),
                writeSource("t/CustomVerb.java", """
                        package t;
                        import jakarta.ws.rs.Path;
                        @Path("/custom")
                        public class CustomVerb {
                            @FOO
                            public String foo() { return ""; }
                        }
                        """),
                writeSource("t/TwoVerbs.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.POST;
                        import jakarta.ws.rs.Path;
                        @Path("/two")
                        public class TwoVerbs {
                            @GET
                            @POST
                            public String both() { return ""; }
                        }
                        """),
                writeSource("t/NoVerb.java", """
                        package t;
                        import jakarta.ws.rs.Path;
                        @Path("/none")
                        public class NoVerb {
                            public String plain() { return ""; }
                        }
                        """),
                writeSource("t/ArrayResult.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        @Path("/array")
                        public class ArrayResult {
                            @GET
                            public String[] all() { return new String[0]; }
                        }
                        """),
                writeSource("t/ObjectParam.java", """
                        package t;
                        import jakarta.ws.rs.GET;
                        import jakarta.ws.rs.Path;
                        import jakarta.ws.rs.QueryParam;
                        @Path("/object")
                        public class ObjectParam {
                            @GET
                            public void find(@QueryParam("q") java.util.UUID q) { }
                        }
                        """));
        assertSkipped(compilation, "t.CustomVerb");
        assertSkipped(compilation, "t.TwoVerbs");
        assertSkipped(compilation, "t.NoVerb");
        assertSkipped(compilation, "t.ArrayResult");
        assertSkipped(compilation, "t.ObjectParam");
    }

    @Test
    void servicesFile_listsGeneratedContributions() throws Exception {
        var compilation = compile(writeSource("t/Listed.java", """
                package t;
                import jakarta.ws.rs.GET;
                import jakarta.ws.rs.Path;

                @Path("/listed")
                public class Listed {
                    @GET
                    public String get() { return ""; }
                }
                """));
        Path services = compilation.outputDir().toPath()
                .resolve("META-INF/services/io.vidocq.microprofile.grimm.spi.gen.OpenApiContribution");
        assertTrue(Files.exists(services));
        assertTrue(Files.readString(services).contains("t.Listed$$GrimmModel"));
    }

    /**
     * A class carrying {@code @OpenAPIDefinition} is listed for the run time, which reads the definition from it: in
     * {@code annotated} discovery mode an {@code Application} subclass is no bean, and no scan ever saw it (grimm
     * BUG-20261030-02).
     */
    @Test
    void theClassesCarryingTheDefinitionAreListed() throws Exception {
        var compilation = compile(writeSource("t/LibraryApi.java", """
                package t;
                import jakarta.ws.rs.ApplicationPath;
                import jakarta.ws.rs.core.Application;
                import org.eclipse.microprofile.openapi.annotations.OpenAPIDefinition;
                import org.eclipse.microprofile.openapi.annotations.info.Info;
                @ApplicationPath("/")
                @OpenAPIDefinition(info = @Info(title = "Library API", version = "1.0"))
                public class LibraryApi extends Application {
                }
                """));

        Path listed = compilation.outputDir().toPath().resolve("META-INF/grimm/openapi-definitions");
        assertEquals(List.of("t.LibraryApi"), Files.readAllLines(listed));
    }

    /**
     * A class carrying {@code @ApplicationPath} is listed too: the run time puts its path in front of the documented
     * paths, and in {@code annotated} discovery mode an {@code Application} subclass with no definition is no bean
     * either (BUG-20261123-49).
     */
    @Test
    void theClassesCarryingTheApplicationPathAreListed() throws Exception {
        var compilation = compile(writeSource("t/ShopApplication.java", """
                package t;
                import jakarta.ws.rs.ApplicationPath;
                import jakarta.ws.rs.core.Application;
                @ApplicationPath("/api")
                public class ShopApplication extends Application {
                }
                """));

        Path listed = compilation.outputDir().toPath().resolve("META-INF/grimm/openapi-definitions");
        assertTrue(Files.exists(listed), "no list written");
        assertEquals(List.of("t.ShopApplication"), Files.readAllLines(listed));
    }
}

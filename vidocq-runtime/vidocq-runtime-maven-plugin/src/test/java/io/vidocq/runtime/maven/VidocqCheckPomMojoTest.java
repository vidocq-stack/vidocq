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
package io.vidocq.runtime.maven;

import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the group-recognition logic after the domain-based reorganization of the runtime
 * extensions: the leaf artifacts moved out of the flat {@code io.vidocq.runtime} group into
 * per-domain {@code io.vidocq.runtime.extensions.*} sub-groups. checkpom must keep recognising
 * them as extensions (otherwise it silently stops pairing extensions with their codegen bundles)
 * and must remember each extension's real group so it resolves the matching codegen there.
 */
class VidocqCheckPomMojoTest {

    @Test
    void isVidocqRuntimeGroup_recognizesLegacyAndReorganizedSubgroups() {
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime"));
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime.extensions.essentials"));
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime.extensions.jakartaee"));
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime.extensions.jakartaee"));
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime.extensions.microprofile"));
        assertTrue(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtime.extensions.repackaged"));

        assertFalse(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.jakartaee.cassini"));
        // Prefix match must be dot-anchored: a group that merely *starts with* the string is not a member.
        assertFalse(VidocqCheckPomMojo.isVidocqRuntimeGroup("io.vidocq.runtimexyz"));
        assertFalse(VidocqCheckPomMojo.isVidocqRuntimeGroup(null));
    }

    @Test
    void collectExtensions_recordsTheGroupOfEachExtensionDependency() throws Exception {
        Model model = new Model();
        model.addDependency(dep("io.vidocq.runtime.extensions.jakartaee",
                "vidocq-runtime-cassini-rest-extension", "0.2.0-SNAPSHOT"));
        // The codegen bundle shares the artifactId prefix but must be excluded — it is an APT
        // bundle, not a runtime extension.
        model.addDependency(dep("io.vidocq.runtime.extensions.jakartaee",
                "vidocq-runtime-cassini-rest-extension-codegen", "0.2.0-SNAPSHOT"));
        // A non-extension runtime module must be ignored.
        model.addDependency(dep("io.vidocq.runtime", "vidocq-runtime-spi", "0.2.0-SNAPSHOT"));
        // A foreign group must be ignored.
        model.addDependency(dep("io.vidocq.jakartaee.cassini", "cassini-api", "0.1.0-SNAPSHOT"));

        VidocqCheckPomMojo mojo = new VidocqCheckPomMojo();
        setProject(mojo, new MavenProject(model));

        Map<String, String> groups = new LinkedHashMap<>();
        Map<String, String> extensions = mojo.collectExtensions(groups);

        assertEquals(1, extensions.size(), "only the runtime extension should be collected");
        assertTrue(extensions.containsKey("vidocq-runtime-cassini-rest-extension"));
        assertEquals("io.vidocq.runtime.extensions.jakartaee",
                groups.get("vidocq-runtime-cassini-rest-extension"),
                "the extension's actual sub-group must be recorded so the codegen resolves there");
    }

    private static Dependency dep(String groupId, String artifactId, String version) {
        Dependency d = new Dependency();
        d.setGroupId(groupId);
        d.setArtifactId(artifactId);
        d.setVersion(version);
        return d;
    }

    @Test
    void aDevOnlyDependencyOutsideTestScopeIsReported(@TempDir Path dir) throws Exception {
        Path marked = DevOnlyJarsTest.jar(dir, "console.jar", "true");
        Dependency compile = dependency("vidocq-runtime-devconsole-extension", null);
        Dependency test = dependency("vidocq-runtime-devconsole-extension", "test");
        Dependency plain = dependency("vidocq-runtime-core", "compile");

        List<String> issues = VidocqCheckPomMojo.findDevOnlyDeclarations(
                List.of(compile, test, plain),
                d -> d.getArtifactId().contains("devconsole") ? Optional.of(marked)
                        : Optional.of(jarRethrowsUnchecked(dir, "core.jar", null)));

        assertEquals(List.of(DevOnlyJars.droppedWarning("vidocq-runtime-devconsole-extension")),
                issues);
    }

    /**
     * The dev-only warning does not depend on the codegen checks: a module with no extension/codegen coupling still
     * learns that its declared dev-only dependency is never packaged.
     */
    @Test
    void aDevOnlyDependencyIsReportedEvenWithNothingElseToCheck(@TempDir Path dir) throws Exception {
        Path marked = DevOnlyJarsTest.jar(dir, "knock-dev.jar", "true");
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(dependency("vidocq-runtime-knock-health-extension-dev", "compile"));
        List<String> warnings = new ArrayList<>();

        checkpom(new MavenProject(model), marked, warnings).execute();

        assertEquals(List.of(DevOnlyJars.droppedWarning("vidocq-runtime-knock-health-extension-dev")), warnings);
    }

    /** A dev-only module (a {@code -dev} companion, the console) depends on dev tools by design: no warning. */
    @Test
    void aDevOnlyModuleIsNotWarnedAboutItsDevOnlyDependencies(@TempDir Path dir) throws Exception {
        Path marked = DevOnlyJarsTest.jar(dir, "console.jar", "true");
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(dependency("vidocq-runtime-knock-health-extension-dev", "compile"));
        Plugin jar = new Plugin();
        jar.setGroupId("org.apache.maven.plugins");
        jar.setArtifactId("maven-jar-plugin");
        jar.setConfiguration(Xpp3DomBuilder.build(new StringReader("<configuration><archive><manifestEntries>"
                + "<Vidocq-Dev-Only>true</Vidocq-Dev-Only></manifestEntries></archive></configuration>")));
        Build build = new Build();
        build.addPlugin(jar);
        model.setBuild(build);
        MavenProject project = new MavenProject(model);
        List<String> warnings = new ArrayList<>();

        assertTrue(VidocqCheckPomMojo.isDevOnlyProject(project));
        assertFalse(VidocqCheckPomMojo.isDevOnlyProject(new MavenProject(new Model())));
        checkpom(project, marked, warnings).execute();

        assertEquals(List.of(), warnings);
    }

    /**
     * #147: a dev-only module depends on its runtime extension for its live API only and generates nothing: its
     * missing codegen bundle is not an issue. Any other module still fails on it.
     */
    @Test
    void aDevOnlyModuleNeedsNoCodegenBundleForTheExtensionItReads(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "knock.jar", null);
        Model devModel = new Model();
        devModel.setPackaging("jar");
        devModel.addDependency(dependency("vidocq-runtime-knock-health-extension", "compile"));
        Plugin jar = new Plugin();
        jar.setGroupId("org.apache.maven.plugins");
        jar.setArtifactId("maven-jar-plugin");
        jar.setConfiguration(Xpp3DomBuilder.build(new StringReader("<configuration><archive><manifestEntries>"
                + "<Vidocq-Dev-Only>true</Vidocq-Dev-Only></manifestEntries></archive></configuration>")));
        Build build = new Build();
        build.addPlugin(jar);
        devModel.setBuild(build);
        Model plainModel = new Model();
        plainModel.setPackaging("jar");
        plainModel.addDependency(dependency("vidocq-runtime-knock-health-extension", "compile"));
        plainModel.setBuild(compilerWith(CORE_CODEGEN_PATH));

        assertDoesNotThrow(() -> strictCheckpom(new MavenProject(devModel), plain).execute());
        MojoFailureException failure = assertThrows(MojoFailureException.class,
                () -> strictCheckpom(new MavenProject(plainModel), plain).execute());
        assertTrue(failure.getMessage().contains("1 issue(s)"), failure.getMessage());
    }

    /**
     * ravel#21: the message named a consequence true for Cassini only ("the runtime falls back to
     * reflection-based adapters"), while a missing Ravel bundle fails the compilation. Whatever the
     * extension, the message gives the entry to add, ready to paste.
     */
    @Test
    void aMissingCodegenBundleIsReportedWithTheEntryToAdd(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "ravel.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        Dependency ravel = new Dependency();
        ravel.setGroupId("io.vidocq.runtime.extensions.microprofile");
        ravel.setArtifactId("vidocq-runtime-ravel-config-extension");
        ravel.setVersion("0.4.0");
        model.addDependency(ravel);
        model.setBuild(compilerWith(CORE_CODEGEN_PATH));
        List<String> errors = new ArrayList<>();
        VidocqCheckPomMojo mojo = strictCheckpom(new MavenProject(model), plain);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }

            @Override
            public void error(CharSequence content) {
                errors.add(content.toString());
            }
        });

        assertThrows(MojoFailureException.class, mojo::execute);

        assertEquals(1, errors.size(), errors.toString());
        String expected = """
                <path>
                    <groupId>io.vidocq.runtime.extensions.microprofile</groupId>
                    <artifactId>vidocq-runtime-ravel-config-extension-codegen</artifactId>
                    <version>0.4.0</version>
                </path>""";
        assertTrue(errors.getFirst().contains(expected), errors.getFirst());
        assertFalse(errors.getFirst().contains("reflection"), errors.getFirst());
    }

    /**
     * Vidocq/vidocq#237: IntelliJ's Maven import ignores a processor path of type pom, so IntelliJ's own build runs
     * no processor. Maven still builds such a pom, so checkpom warns, naming the line to remove, and never fails.
     */
    @Test
    void aCodegenPathOfTypePomIsWarnedAboutAndNeverFails(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "cassini.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        Dependency cassini = new Dependency();
        cassini.setGroupId("io.vidocq.runtime.extensions.jakartaee");
        cassini.setArtifactId("vidocq-runtime-cassini-rest-extension");
        cassini.setVersion("0.4.0");
        model.addDependency(cassini);
        Plugin compiler = new Plugin();
        compiler.setGroupId("org.apache.maven.plugins");
        compiler.setArtifactId("maven-compiler-plugin");
        compiler.setConfiguration(Xpp3DomBuilder.build(new StringReader("<configuration><annotationProcessorPaths>"
                + "<path><groupId>io.vidocq.runtime</groupId><artifactId>vidocq-runtime-core-codegen</artifactId>"
                + "<version>0.4.0</version></path>"
                + "<path><groupId>io.vidocq.runtime.extensions.jakartaee</groupId>"
                + "<artifactId>vidocq-runtime-cassini-rest-extension-codegen</artifactId><version>0.4.0</version>"
                + "<type>pom</type></path></annotationProcessorPaths></configuration>")));
        Build build = new Build();
        build.addPlugin(compiler);
        model.setBuild(build);
        VidocqCheckPomMojo mojo = strictCheckpom(new MavenProject(model), plain);
        List<String> warnings = new ArrayList<>();
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void warn(CharSequence content) {
                warnings.add(content.toString());
            }

            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }
        });

        assertDoesNotThrow(mojo::execute);

        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.contains("'vidocq-runtime-cassini-rest-extension-codegen'"), warning);
        assertTrue(warning.contains("<type>pom</type>"), warning);
        assertTrue(warning.contains("IntelliJ"), warning);
        assertTrue(warning.contains("Vidocq/vidocq#237"), warning);
    }

    /**
     * Vidocq/vidocq#314: an extension that ships {@code META-INF/vidocq/extension.properties} names its codegen
     * bundle there. checkpom asks for that bundle, whatever its name, and resolves nothing to find it.
     */
    @Test
    void theExtensionDescriptorNamesTheCodegenBundle(@TempDir Path dir) throws Exception {
        Path jar = jarWithDescriptor(dir, "id = rest-cassini\ncodegen = cassini-rest-processors\n");
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(cassini());
        model.setBuild(compilerWith(CORE_CODEGEN_PATH));
        List<String> errors = new ArrayList<>();

        assertThrows(MojoFailureException.class, checkpomPublishingNoCodegen(new MavenProject(model), jar, errors)::execute);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().contains("<artifactId>cassini-rest-processors</artifactId>"), errors.getFirst());
    }

    /** Vidocq/vidocq#314: a descriptor without {@code codegen} says the extension ships no bundle. */
    @Test
    void anExtensionWhoseDescriptorNamesNoCodegenNeedsNone(@TempDir Path dir) throws Exception {
        Path jar = jarWithDescriptor(dir, "id = rest-cassini\ndescription = Jakarta REST\n");
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(cassini());
        model.setBuild(compilerWith(CORE_CODEGEN_PATH));

        // Every codegen artifact resolves here: by convention, checkpom would ask for one.
        assertDoesNotThrow(() -> strictCheckpom(new MavenProject(model), jar).execute());
    }

    /** A jar holding {@code descriptor} as its {@code META-INF/vidocq/extension.properties}. */
    private static Path jarWithDescriptor(Path dir, String descriptor) throws IOException {
        Path jar = dir.resolve("extension.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new ZipEntry(ExtensionDescriptor.RESOURCE));
            out.write(descriptor.getBytes(StandardCharsets.ISO_8859_1));
            out.closeEntry();
        }
        return jar;
    }

    /** A failing checkpom mojo for which no codegen artifact resolves, errors captured. */
    private static VidocqCheckPomMojo checkpomPublishingNoCodegen(MavenProject project, Path jar, List<String> errors)
            throws Exception {
        VidocqCheckPomMojo mojo = new VidocqCheckPomMojo() {
            @Override
            Optional<Path> resolvedJar(Dependency d) {
                return Optional.of(jar);
            }

            @Override
            boolean codegenArtifactExists(String artifactId, String groupId, String version) {
                return false;
            }
        };
        setProject(mojo, project);
        Field failOnMissing = VidocqCheckPomMojo.class.getDeclaredField("failOnMissing");
        failOnMissing.setAccessible(true);
        failOnMissing.set(mojo, true);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }

            @Override
            public void error(CharSequence content) {
                errors.add(content.toString());
            }
        });
        return mojo;
    }

    private static final String CORE_CODEGEN_PATH = "<path><groupId>io.vidocq.runtime</groupId>"
            + "<artifactId>vidocq-runtime-core-codegen</artifactId><version>0.4.0</version></path>";

    private static final String CASSINI_CODEGEN_PATH = "<path><groupId>io.vidocq.runtime.extensions.jakartaee"
            + "</groupId><artifactId>vidocq-runtime-cassini-rest-extension-codegen</artifactId>"
            + "<version>0.4.0</version></path>";

    /**
     * BUG-20261023-02: an application's annotationProcessorPaths without combine.children="append" replaces the
     * parent's vidocq-runtime-core-codegen entry, so the Vauban indexer generates no bean factory. checkpom said
     * "all aligned".
     */
    @Test
    void aMissingCoreCodegenIsReported(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "cassini.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(cassini());
        model.setBuild(compilerWith("<path><groupId>org.mapstruct</groupId>"
                + "<artifactId>mapstruct-processor</artifactId><version>1.6.3</version></path>"
                + CASSINI_CODEGEN_PATH));
        List<String> errors = new ArrayList<>();
        VidocqCheckPomMojo mojo = strictCheckpom(new MavenProject(model), plain);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }

            @Override
            public void error(CharSequence content) {
                errors.add(content.toString());
            }
        });

        assertThrows(MojoFailureException.class, mojo::execute);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().contains("'vidocq-runtime-core-codegen'"), errors.getFirst());
        assertTrue(errors.getFirst().contains("combine.children=\"append\""), errors.getFirst());
    }

    @Test
    void theCoreCodegenFromTheParentSatisfiesTheCheck(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "cassini.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(cassini());
        model.setBuild(compilerWith(CORE_CODEGEN_PATH + CASSINI_CODEGEN_PATH));

        assertDoesNotThrow(() -> strictCheckpom(new MavenProject(model), plain).execute());
    }

    /**
     * BUG-20261204-72: the plugin wires the bundle of the Servlet extension for the WebSocket one, which brings it, and
     * the check runs on what the plugin wired.
     */
    @Test
    void theBundleOfAnExtensionADeclaredOneBringsIsNoOrphan(@TempDir Path dir) throws Exception {
        Path websocket = jarWithDescriptor(dir, "id = websocket-foy\n");
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(dep("io.vidocq.runtime.extensions.jakartaee", "vidocq-runtime-foy-websocket-extension",
                "0.4.0"));
        model.setBuild(compilerWith(CORE_CODEGEN_PATH + """
                <path>
                    <groupId>io.vidocq.runtime.extensions.jakartaee</groupId>
                    <artifactId>vidocq-runtime-foy-servlet-extension-codegen</artifactId>
                    <version>0.4.0</version>
                </path>
                """));
        VidocqCheckPomMojo mojo = strictCheckpom(new MavenProject(model), websocket);

        assertDoesNotThrow(mojo::execute);
    }

    /** A module that turns annotation processing off runs no processor at all: no indexer to miss. */
    @Test
    void aModuleWithoutAnnotationProcessingNeedsNoCoreCodegen(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "cassini.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        model.addDependency(cassini());
        Build build = compilerWith(CASSINI_CODEGEN_PATH);
        Xpp3Dom configuration = (Xpp3Dom) build.getPlugins().getFirst().getConfiguration();
        Xpp3Dom proc = new Xpp3Dom("proc");
        proc.setValue("none");
        configuration.addChild(proc);
        model.setBuild(build);

        assertDoesNotThrow(() -> strictCheckpom(new MavenProject(model), plain).execute());
    }

    private static Dependency cassini() {
        Dependency cassini = new Dependency();
        cassini.setGroupId("io.vidocq.runtime.extensions.jakartaee");
        cassini.setArtifactId("vidocq-runtime-cassini-rest-extension");
        cassini.setVersion("0.4.0");
        return cassini;
    }

    /** A build whose maven-compiler-plugin lists {@code paths} in its annotationProcessorPaths. */
    private static Build compilerWith(String paths) throws Exception {
        Plugin compiler = new Plugin();
        compiler.setGroupId("org.apache.maven.plugins");
        compiler.setArtifactId("maven-compiler-plugin");
        compiler.setConfiguration(Xpp3DomBuilder.build(new StringReader(
                "<configuration><annotationProcessorPaths>" + paths + "</annotationProcessorPaths></configuration>")));
        Build build = new Build();
        build.addPlugin(compiler);
        return build;
    }

    /** A checkpom mojo failing on its issues, every codegen bundle published, every dependency resolving to jar. */
    private static VidocqCheckPomMojo strictCheckpom(MavenProject project, Path jarFile) throws Exception {
        VidocqCheckPomMojo mojo = new VidocqCheckPomMojo() {
            @Override
            Optional<Path> resolvedJar(Dependency d) {
                return Optional.of(jarFile);
            }

            @Override
            boolean codegenArtifactExists(String artifactId, String groupId, String version) {
                return true;
            }
        };
        setProject(mojo, project);
        Field failOnMissing = VidocqCheckPomMojo.class.getDeclaredField("failOnMissing");
        failOnMissing.setAccessible(true);
        failOnMissing.set(mojo, true);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }

            @Override
            public void error(CharSequence content) {
                // Kept quiet as well: the test checks what the mojo does, not what it logs.
            }
        });
        return mojo;
    }

    /** A checkpom mojo on {@code project} whose every dependency resolves to {@code jar}, warnings captured. */
    private static VidocqCheckPomMojo checkpom(MavenProject project, Path jar, List<String> warnings)
            throws Exception {
        VidocqCheckPomMojo mojo = new VidocqCheckPomMojo() {
            @Override
            Optional<Path> resolvedJar(Dependency d) {
                return Optional.of(jar);
            }
        };
        setProject(mojo, project);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void warn(CharSequence content) {
                warnings.add(content.toString());
            }

            @Override
            public void info(CharSequence content) {
                // Only the errors matter here.
            }
        });
        return mojo;
    }

    private static Path jarRethrowsUnchecked(Path dir, String name, String devOnly) {
        try {
            return DevOnlyJarsTest.jar(dir, name, devOnly);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Dependency dependency(String artifactId, String scope) {
        Dependency d = new Dependency();
        d.setGroupId("io.vidocq.runtime.extensions.essentials");
        d.setArtifactId(artifactId);
        d.setVersion("0.2.0-SNAPSHOT");
        d.setScope(scope);
        return d;
    }

    /**
     * BUG-20261031-05, -06, -07: checkpom reads the effective model, the plugin's dependencies a parent declares
     * included, and says which piece of the pool's dev service is missing.
     */
    @Test
    void aDevServiceWithoutItsPiecesIsReported() {
        Dependency pool = dep("io.vidocq.runtime.extensions.jakartaee", "vidocq-runtime-mansart-pool-extension",
                "0.4.0");
        Plugin plugin = new Plugin();
        plugin.setGroupId("io.vidocq.runtime");
        plugin.setArtifactId("vidocq-runtime-maven-plugin");

        List<String> gaps = VidocqCheckPomMojo.findDevServiceGaps(List.of(pool), plugin);
        assertEquals(3, gaps.size(), gaps.toString());
        assertTrue(gaps.get(0).contains("vidocq-runtime-devservice-postgres"), gaps.toString());

        plugin.addDependency(dep("io.vidocq.runtime", "vidocq-runtime-devservice-postgres", "0.4.0"));
        Dependency host = dep("io.vidocq.runtime", "vidocq-runtime-devservices-junit", "0.4.0");
        host.setScope("test");
        Dependency provider = dep("io.vidocq.runtime", "vidocq-runtime-devservice-postgres", "0.4.0");
        provider.setScope("test");
        Dependency driver = dep("org.postgresql", "postgresql", "42.7.10");
        driver.setScope("runtime");
        assertEquals(List.of(), VidocqCheckPomMojo.findDevServiceGaps(List.of(pool, host, provider, driver), plugin));
        assertEquals(List.of(), VidocqCheckPomMojo.findDevServiceGaps(List.of(dep("org.acme", "lib", "1")), null));
    }

    /**
     * BUG-20270101-13: on a configured H2 URL the PostgreSQL dev service does not start, so checkpom does not ask for
     * it; on a PostgreSQL URL it still does.
     */
    @Test
    void aPoolOnAnotherDatabasesUrlHasNoDevServiceGap(@TempDir Path project) throws IOException {
        Dependency pool = dep("io.vidocq.runtime.extensions.jakartaee", "vidocq-runtime-mansart-pool-extension",
                "0.4.0");
        assertEquals(3, VidocqCheckPomMojo.findDevServiceGaps(List.of(pool), null, project).size(), "no file");
        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.createDirectories(config.getParent());

        Files.writeString(config, "vidocq.pool.url=jdbc:h2:mem:demo\n");
        assertEquals(List.of(), VidocqCheckPomMojo.findDevServiceGaps(List.of(pool), null, project));

        Path outside = project.resolve("conf/vidocq.properties");
        Files.createDirectories(outside.getParent());
        Files.writeString(outside, "vidocq.pool.url=jdbc:postgresql://db/demo\n");
        assertEquals(3, VidocqCheckPomMojo.findDevServiceGaps(List.of(pool), null, project).size(), "conf/");
        Files.delete(outside);

        Files.writeString(config, "vidocq.pool.url=jdbc:postgresql://db/demo\n");
        assertEquals(3, VidocqCheckPomMojo.findDevServiceGaps(List.of(pool), null, project).size());
    }

    /**
     * Vidocq/vidocq#380: IntelliJ IDEA reads the language level from the pom, not from what the plugin adds to the
     * model, so an application without the parent that leaves {@code maven.compiler.release} to the plugin builds on
     * Maven and shows Java 8 in IntelliJ. checkpom says so, a warning, with the line to add.
     */
    @Test
    void aReleaseThePluginAddedIsAskedForInThePomForIntelliJ(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "core.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        MavenProject project = new MavenProject(model);
        project.setContextValue(ApplicationBuild.CONTEXT_KEY,
                List.of("execution checkpom", "property maven.compiler.release=25"));
        List<String> warnings = new ArrayList<>();

        checkpom(project, plain, warnings).execute();

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("<maven.compiler.release>25</maven.compiler.release>"),
                warnings.getFirst());
        assertTrue(warnings.getFirst().contains("IntelliJ"), warnings.getFirst());
    }

    /** With the parent, or with a release the pom sets, the plugin adds no release: nothing to say. */
    @Test
    void aReleaseThePomOrTheParentGivesIsNoWarning(@TempDir Path dir) throws Exception {
        Path plain = DevOnlyJarsTest.jar(dir, "core.jar", null);
        Model model = new Model();
        model.setPackaging("jar");
        MavenProject withTheParent = new MavenProject(model);
        MavenProject withItsOwnRelease = new MavenProject(model);
        withItsOwnRelease.setContextValue(ApplicationBuild.CONTEXT_KEY, List.of("execution checkpom"));
        List<String> warnings = new ArrayList<>();

        checkpom(withTheParent, plain, warnings).execute();
        checkpom(withItsOwnRelease, plain, warnings).execute();

        assertEquals(List.of(), warnings);
    }

    private static void setProject(VidocqCheckPomMojo mojo, MavenProject project) throws Exception {
        Field f = VidocqCheckPomMojo.class.getDeclaredField("project");
        f.setAccessible(true);
        f.set(mojo, project);
    }

    /**
     * vidocq-runtime-parent runs vidocq:generate on every build: an execution a pom declares under an id of its own,
     * as poms written before it did, is redundant. The goal runs once all the same; the note names it for removal.
     */
    @Test
    void anExecutionOfGenerateBesideTheParentsIsNamedRedundant() {
        Plugin plugin = new Plugin();
        plugin.addExecution(execution("generate", "generate"));
        plugin.addExecution(execution("default", "generate", "package"));
        plugin.addExecution(execution("vidocq-checkpom", "checkpom"));

        List<String> notes = VidocqCheckPomMojo.findRedundantGenerateExecutions(plugin);

        assertEquals(1, notes.size(), notes.toString());
        assertTrue(notes.getFirst().contains("'default'"), notes.getFirst());
        assertTrue(notes.getFirst().contains("vidocq-runtime-parent"), notes.getFirst());
    }

    @Test
    void theParentsExecutionAloneIsNoNote() {
        Plugin plugin = new Plugin();
        plugin.addExecution(execution("generate", "generate"));
        plugin.addExecution(execution("default", "package"));

        assertEquals(List.of(), VidocqCheckPomMojo.findRedundantGenerateExecutions(plugin));
        assertEquals(List.of(), VidocqCheckPomMojo.findRedundantGenerateExecutions(null));
    }

    /** Without the parent's execution (another parent), the pom's own is the one that runs: nothing redundant. */
    @Test
    void aPomOfItsOwnWithoutTheParentsExecutionIsNoNote() {
        Plugin plugin = new Plugin();
        plugin.addExecution(execution("default", "generate", "package"));

        assertEquals(List.of(), VidocqCheckPomMojo.findRedundantGenerateExecutions(plugin));
    }

    private static PluginExecution execution(String id, String... goals) {
        PluginExecution execution = new PluginExecution();
        execution.setId(id);
        execution.setGoals(new ArrayList<>(List.of(goals)));
        return execution;
    }
}

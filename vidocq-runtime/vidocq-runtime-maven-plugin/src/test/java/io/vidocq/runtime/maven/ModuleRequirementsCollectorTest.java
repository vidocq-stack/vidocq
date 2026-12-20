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

import io.vidocq.runtime.codegen.commons.Requirement;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Coverage of {@link ModuleRequirementsCollector#applicableTo} — an opens applies only to a module that has the package. */
class ModuleRequirementsCollectorTest {

    @Test
    void opensAppliesOnlyWhenTheModuleContainsThePackage(@TempDir Path out) throws Exception {
        Files.createDirectories(out.resolve("db").resolve("migration"));
        Set<Requirement> required = new LinkedHashSet<>(List.of(
                Requirement.opens("db.migration", "Flyway"),
                Requirement.opens("absent.pkg", "x")));

        Set<Requirement> applicable = ModuleRequirementsCollector.applicableTo(required, out.toFile());

        assertTrue(applicable.contains(Requirement.opens("db.migration", "Flyway")),
                "an opens applies when the module has the package");
        assertFalse(applicable.contains(Requirement.opens("absent.pkg", "x")),
                "an opens for a package the module lacks must be dropped (e.g. an extension that "
                        + "depends on the migration extension but ships no db.migration)");
    }

    /**
     * Flyway reads {@code db/migration} and every folder below it: in a jlink image the module must open
     * {@code db.migration.v2} too, or its scripts are not found (BUG-20261115-06, the tutorial session).
     * An empty folder is no package and needs no {@code opens}.
     */
    @Test
    void opensReachesTheSubPackagesThatHoldAFile(@TempDir Path out) throws Exception {
        Path migration = Files.createDirectories(out.resolve("db/migration"));
        Files.writeString(migration.resolve("V1__init.sql"), "create table t (id int);");
        Path v2 = Files.createDirectories(migration.resolve("v2"));
        Files.writeString(v2.resolve("V2__first_row.sql"), "insert into t values (1);");
        Files.createDirectories(migration.resolve("empty"));

        Set<Requirement> applicable = ModuleRequirementsCollector.applicableTo(
                Set.of(Requirement.opens("db.migration", "Flyway reads its scripts there")), out.toFile());

        assertEquals(List.of("db.migration", "db.migration.v2"),
                applicable.stream().map(Requirement::name).sorted().toList());
    }

    /** The folder the catalog names for a migration backend is a package the application opens. */
    @Test
    void catalogResourcePackagesAreCollectedAsOpens(@TempDir Path empty) {
        Artifact flyway = artifact("io.vidocq.runtime.extensions.essentials",
                "vidocq-runtime-flyway-migration-extension", empty);

        Set<Requirement> collected = ModuleRequirementsCollector.collect(Set.of(flyway), new SystemStreamLog());

        assertTrue(collected.stream().anyMatch(r -> r.kind() == Requirement.Kind.OPENS
                && "db.migration".equals(r.name())), collected::toString);
    }

    /**
     * The folder a backend reads is asked for by that backend alone, not by the migration extension: an application
     * whose backend reads another folder keeps its scripts without opening {@code db.migration} (BUG-20261205-24).
     */
    @Test
    void onlyFlywayAsksForTheFolderFlywayReads() {
        Artifact migration = extension("vidocq-runtime-migration-extension");
        Artifact flyway = extension("vidocq-runtime-flyway-migration-extension");

        assertEquals(List.of("db.migration"), opens(Set.of(migration, flyway)));
        assertEquals(List.of(), opens(Set.of(migration)));
    }

    /** VDSMLT reads the same folder as Flyway, and says so itself: the application opens it for either. */
    @Test
    void vdsmltAsksForTheFolderItReads() {
        Artifact migration = extension("vidocq-runtime-migration-extension");
        Artifact vdsmlt = extension("vidocq-runtime-vdsmlt-migration-extension");

        assertEquals(List.of("db.migration"), opens(Set.of(migration, vdsmlt)));
    }

    private static List<String> opens(Set<Artifact> artifacts) {
        return ModuleRequirementsCollector.collect(artifacts, new SystemStreamLog()).stream()
                .filter(r -> r.kind() == Requirement.Kind.OPENS).map(Requirement::name).sorted().toList();
    }

    /** An extension of this reactor, with the resources it ships. */
    private static Artifact extension(String artifactId) {
        return artifact("io.vidocq.runtime.extensions.essentials", artifactId, Path.of(
                "../vidocq-runtime-extensions/vidocq-runtime-extensions-essentials", artifactId, "src/main/resources"));
    }

    @Test
    void requiresAlwaysApplies(@TempDir Path out) {
        Set<Requirement> applicable = ModuleRequirementsCollector.applicableTo(
                Set.of(Requirement.requires("java.sql", "x")), out.toFile());
        assertTrue(applicable.contains(Requirement.requires("java.sql", "x")));
    }

    @Test
    void nullOutputDirectoryDropsOpens() {
        assertTrue(ModuleRequirementsCollector.applicableTo(
                Set.of(Requirement.opens("db.migration", "x")), null).isEmpty());
    }

    /**
     * An extension that ships no {@link io.vidocq.runtime.codegen.commons.ModuleRequirementsDescriptor#RESOURCE}
     * descriptor -- which is all of ours -- still states its {@code requires} in the extension catalog,
     * and the check has to see them: Cassini does not re-export Jakarta REST, so an application that uses it
     * has to require {@code jakarta.ws.rs} itself.
     */
    @Test
    void catalogRequiresAreCollectedForAnExtensionWithoutADescriptor(@TempDir Path empty) {
        Artifact cassini = artifact("io.vidocq.runtime.extensions.jakartaee.core",
                "vidocq-runtime-cassini-rest-extension", empty);

        Set<Requirement> collected = ModuleRequirementsCollector.collect(Set.of(cassini), new SystemStreamLog());

        assertEquals(
                List.of("io.vidocq.cassini.api", "jakarta.cdi", "jakarta.inject", "jakarta.json.bind",
                        "jakarta.ws.rs"),
                collected.stream().filter(r -> r.kind() == Requirement.Kind.REQUIRES)
                        .map(Requirement::name).sorted().toList(),
                "the catalog's module-info.requires of rest-cassini must be collected");
        assertTrue(collected.stream().allMatch(r -> !r.reason().isBlank()),
                "every requirement carries a reason, so the goals can explain the fix");
    }

    @Test
    void anArtifactOutsideTheCatalogContributesNothing(@TempDir Path empty) {
        Artifact plain = artifact("org.example", "not-an-extension", empty);
        assertTrue(ModuleRequirementsCollector.collect(Set.of(plain), new SystemStreamLog()).isEmpty());
    }

    /** A {@code requires static} of the catalog is collected as a static requirement, never as a plain {@code requires}. */
    @Test
    void catalogRequiresStaticIsNotReportedAsAPlainRequires(@TempDir Path empty) {
        Artifact mansartData = artifact("io.vidocq.runtime.extensions.jakartaee.web",
                "vidocq-runtime-mansart-data-extension", empty);

        Set<Requirement> collected = ModuleRequirementsCollector.collect(Set.of(mansartData), new SystemStreamLog());

        assertTrue(collected.stream()
                        .noneMatch(r -> "java.compiler".equals(r.name())
                                && r.kind() == Requirement.Kind.REQUIRES),
                "data-mansart declares java.compiler as requires static, which must not become a plain requires");
        assertTrue(collected.stream()
                        .anyMatch(r -> "java.compiler".equals(r.name())
                                && r.kind() == Requirement.Kind.REQUIRES_STATIC),
                "it must be collected as a static requirement instead");
    }

    @Test
    void aCatalogRequiresIsDroppedForAModuleThatUsesNoneOfTheExtensionsApi(@TempDir Path empty) {
        Set<Requirement> required = Set.of(
                Requirement.requires("jakarta.ws.rs", "rest-cassini does not re-export it"),
                Requirement.requiresStatic("java.compiler", "generated sources need it"));

        // Vidocq's own rest-cassini dev panel: it depends on the extension to extend it and imports
        // nothing from Jakarta REST, so the check must demand nothing (BUG-20261109-01).
        Set<Requirement> applicable =
                ModuleRequirementsCollector.applicableTo(required, empty.toFile(), Optional.of(Set.of()));

        assertTrue(applicable.isEmpty(), "a module that uses none of the API needs no requires: " + applicable);
    }

    @Test
    void aCatalogRequiresIsKeptForAModuleThatUsesTheApi(@TempDir Path empty) {
        Set<Requirement> required = Set.of(
                Requirement.requires("jakarta.ws.rs", "rest-cassini does not re-export it"),
                Requirement.requires("jakarta.json.bind", "rest-cassini does not re-export it"));

        Set<Requirement> applicable = ModuleRequirementsCollector.applicableTo(
                required, empty.toFile(), Optional.of(Set.of("jakarta.ws.rs")));

        assertEquals(1, applicable.size(), "only the module actually used stays: " + applicable);
        assertEquals("requires jakarta.ws.rs;", applicable.iterator().next().directive());
    }

    @Test
    void withoutUsageInformationNoRequiresIsFilteredOut(@TempDir Path empty) {
        Set<Requirement> required = Set.of(Requirement.requires("jakarta.ws.rs", "x"));

        // null means "could not tell" -- the check must stay conservative rather than silently pass.
        assertEquals(1, ModuleRequirementsCollector.applicableTo(required, empty.toFile(), Optional.empty()).size());
    }

    @Test
    void aModuleWithoutCompiledMainCodeNeedsNothing(@TempDir Path noClasses) {
        // A test-only integration module: target/classes exists but holds no class file, so nothing
        // in it can use an extension's API and no directive may be demanded (BUG-20261109-01).
        assertEquals(Optional.of(Set.of()),
                ModuleRequirementsCollector.modulesInUse(noClasses.toFile(), Set.of(), new SystemStreamLog()));
    }

    @Test
    void aMissingOutputDirectoryNeedsNothing() {
        assertEquals(Optional.of(Set.of()), ModuleRequirementsCollector.modulesInUse(
                new java.io.File("does-not-exist"), Set.of(), new SystemStreamLog()));
    }

    // --- modulesInUse: the usage analysis behind the requires filter ---

    @Test
    void aReferencedSystemModuleIsInUse(@TempDir Path classes) throws Exception {
        writeClassReferencing(classes, "io.app", "Uses", ClassDesc.of("java.sql", "Date"));

        Set<String> inUse = ModuleRequirementsCollector.modulesInUse(classes.toFile(), Set.of(), new SystemStreamLog())
                .orElseThrow();

        assertTrue(inUse.contains("java.sql"), "java.sql exports java.sql, which the class names: " + inUse);
        assertFalse(inUse.contains("java.compiler"), "nothing here touches javax.annotation.processing: " + inUse);
    }

    @Test
    void javaCompilerIsInUseOnlyForAModuleTouchingAnnotationProcessing(@TempDir Path classes) throws Exception {
        writeClassReferencing(classes, "io.app", "Generated",
                ClassDesc.of("javax.annotation.processing", "Generated"));

        assertTrue(ModuleRequirementsCollector
                        .modulesInUse(classes.toFile(), Set.of(), new SystemStreamLog())
                        .orElseThrow()
                        .contains("java.compiler"),
                "this is what keeps `requires static java.compiler` honest");
    }

    @Test
    void anAutomaticModuleOnThePathCountsAllItsPackages(@TempDir Path dir) throws Exception {
        // A jar without module-info is an automatic module: it offers every package it holds.
        Path jar = jarContaining(dir.resolve("vendor.lib-1.0.jar"), "com.vendor.api", "Client");
        Path classes = Files.createDirectories(dir.resolve("classes"));
        writeClassReferencing(classes, "io.app", "Consumer", ClassDesc.of("com.vendor.api", "Client"));

        Set<String> inUse = ModuleRequirementsCollector.modulesInUse(
                classes.toFile(), Set.of(artifact("com.vendor", "lib", jar)), new SystemStreamLog()).orElseThrow();

        assertTrue(inUse.contains("vendor.lib"), "automatic module named from the jar: " + inUse);
    }

    @Test
    void anUnreadableModulePathLeavesEveryRequirementInPlace(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("classes"));
        writeClassReferencing(classes, "io.app", "Uses", ClassDesc.of("java.sql", "Date"));
        Path broken = Files.write(dir.resolve("broken.jar"), new byte[] {1, 2, 3});

        Optional<Set<String>> inUse = ModuleRequirementsCollector.modulesInUse(
                classes.toFile(), Set.of(artifact("com.vendor", "broken", broken)), new SystemStreamLog());

        // An empty Optional means "could not tell", and applicableTo then filters no requires away.
        assertEquals(1, ModuleRequirementsCollector.applicableTo(
                        Set.of(Requirement.requires("jakarta.ws.rs", "x")), classes.toFile(), inUse)
                .size(),
                "a module path ModuleFinder rejects must not silently drop requirements");
    }

    /** A class whose only interesting feature is a field of {@code referenced}. */
    private static void writeClassReferencing(Path classes, String pkg, String name, ClassDesc referenced)
            throws Exception {
        ClassDesc type = ClassDesc.of(pkg, name);
        byte[] bytes = ClassFile.of().build(type, cb -> cb.withField("field", referenced, ClassFile.ACC_PRIVATE));
        Path file = classes.resolve(pkg.replace('.', '/')).resolve(name + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    /** A jar with one class and no module-info, so ModuleFinder sees an automatic module. */
    private static Path jarContaining(Path jar, String pkg, String name) throws Exception {
        ClassDesc type = ClassDesc.of(pkg, name);
        byte[] bytes = ClassFile.of().build(type, cb -> {});
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream jos = new JarOutputStream(out)) {
            jos.putNextEntry(new JarEntry(pkg.replace('.', '/') + "/" + name + ".class"));
            jos.write(bytes);
            jos.closeEntry();
        }
        return jar;
    }

    private static Artifact artifact(String groupId, String artifactId, Path file) {
        Artifact artifact = new DefaultArtifact(groupId, artifactId, "0.4.0", "compile", "jar", null,
                new DefaultArtifactHandler("jar"));
        artifact.setFile(file.toFile());
        return artifact;
    }
}

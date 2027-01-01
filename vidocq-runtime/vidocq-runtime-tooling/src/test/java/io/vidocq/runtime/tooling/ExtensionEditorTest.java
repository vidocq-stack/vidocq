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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Adding and removing extensions on a project directory, as the CLI and the Maven plugin both do. */
class ExtensionEditorTest {

    private static final String POM = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <parent>
                <groupId>io.vidocq.runtime</groupId>
                <artifactId>vidocq-runtime-parent</artifactId>
                <version>9.9.9</version>
              </parent>
              <artifactId>demo</artifactId>
            %s</project>
            """;

    /**
     * A project that imports the BOM under a parent of its own and declares the plugin as a plain plugin: nothing
     * wires the codegen bundles for it, so the edits write their processor paths.
     */
    private static final String UNWIRED_POM = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <artifactId>demo</artifactId>
              <dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>io.vidocq.runtime</groupId>
                    <artifactId>vidocq-runtime-bom</artifactId>
                    <version>9.9.9</version>
                    <type>pom</type>
                    <scope>import</scope>
                  </dependency>
                </dependencies>
              </dependencyManagement>
            %s</project>
            """;

    private static final String REPLACING_PATHS = """
              <build>
                <plugins>
                  <plugin>
                    <groupId>org.apache.maven.plugins</groupId>
                    <artifactId>maven-compiler-plugin</artifactId>
                    <configuration>
                      <annotationProcessorPaths>
                        <path>
                          <groupId>org.mapstruct</groupId>
                          <artifactId>mapstruct-processor</artifactId>
                          <version>1.6.3</version>
                        </path>
                      </annotationProcessorPaths>
                    </configuration>
                  </plugin>
                </plugins>
              </build>
            """;

    /** The Vauban indexer, as an application without a Vidocq parent lists it, before its first path. */
    private static final String INDEXER_THEN_PATH = "<path><groupId>io.vidocq.runtime</groupId>"
            + "<artifactId>vidocq-runtime-core-codegen</artifactId><version>0.4.0</version></path>\n<path>";

    @TempDir
    Path project;

    private final RecordingReporter reporter = new RecordingReporter();

    @Test
    void addWritesTheDependencyTheCodegenPathAndTheModuleDirectives() throws IOException {
        writeUnwiredPom("");
        writeModuleInfo();

        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini"), true);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome);
        String pom = pom();
        assertTrue(pom.contains("<artifactId>vidocq-runtime-cassini-rest-extension</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>vidocq-runtime-cassini-rest-extension-codegen</artifactId>"), pom);
        assertEquals(List.of("9.9.9", "3.15.0"), versions(pom), "the BOM's and the compiler plugin's:\n" + pom);
        assertTrue(Files.readString(moduleInfo()).contains("requires io.vidocq.runtime.extensions.jakartaee.cassini;"));
        assertTrue(reporter.lines.contains(
                "success: Added rest-cassini (io.vidocq.runtime.extensions.jakartaee:vidocq-runtime-cassini-rest-extension)"),
                reporter.lines.toString());
        assertTrue(reporter.lines.contains(
                "success: Wired vidocq-runtime-cassini-rest-extension-codegen (annotationProcessorPaths)"),
                reporter.lines.toString());
    }

    /**
     * Vidocq/vidocq#339 (evolution 2): from 0.4.0 the parent loads the plugin as a build extension, which puts the
     * codegen bundle on the processor path at build time: the pom gets the dependency alone.
     */
    @Test
    void underAParentFrom040TheExtensionIsTheDependencyAlone() throws IOException {
        writePom("");
        writeModuleInfo();

        edit(List.of("rest-cassini"), true);

        String pom = pom();
        assertTrue(pom.contains("<artifactId>vidocq-runtime-cassini-rest-extension</artifactId>"), pom);
        assertFalse(pom.contains("codegen"), pom);
        assertFalse(pom.contains("annotationProcessorPaths"), pom);
        assertTrue(Files.readString(moduleInfo()).contains("requires io.vidocq.runtime.extensions.jakartaee.cassini;"));
        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("Wired")), reporter.lines.toString());
    }

    /** A pom written before 0.4.0 keeps its explicit path; removing the extension still removes it. */
    @Test
    void underAParentFrom040RemovingAnExtensionRemovesAPathLeftFromBefore() throws IOException {
        writePom("""
                  <dependencies>
                    <dependency>
                      <groupId>io.vidocq.runtime.extensions.jakartaee</groupId>
                      <artifactId>vidocq-runtime-cassini-rest-extension</artifactId>
                    </dependency>
                  </dependencies>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-compiler-plugin</artifactId>
                        <configuration>
                          <annotationProcessorPaths combine.children="append">
                            <path>
                              <groupId>io.vidocq.runtime.extensions.jakartaee</groupId>
                              <artifactId>vidocq-runtime-cassini-rest-extension-codegen</artifactId>
                            </path>
                          </annotationProcessorPaths>
                        </configuration>
                      </plugin>
                    </plugins>
                  </build>
                """);

        edit(List.of("rest-cassini"), false);

        assertFalse(pom().contains("cassini"), pom());
    }

    /** A plain pom that declares the plugin with extensions=true is wired the same way. */
    @Test
    void aPluginDeclaredAsABuildExtensionWiresTheCodegenBundles() throws IOException {
        writeUnwiredPom("""
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-maven-plugin</artifactId>
                        <version>9.9.9</version>
                        <extensions>true</extensions>
                      </plugin>
                    </plugins>
                  </build>
                """);

        edit(List.of("rest-cassini"), true);

        assertFalse(pom().contains("codegen"), pom());
    }

    /**
     * Vidocq/vidocq#938: the dev service of the extension makes this pom declare the plugin for the first time. Without
     * {@code <extensions>}, it would be there for {@code vidocq doctor} and run none of its goals.
     */
    @Test
    void aPluginDeclaredForADevServiceIsABuildExtension() throws IOException {
        writeUnwiredPom("");

        edit(List.of("pool-mansart"), true);

        String plugin = pom().substring(pom().indexOf("<artifactId>vidocq-runtime-maven-plugin</artifactId>"));
        assertTrue(plugin.substring(0, plugin.indexOf("<dependencies>")).contains("<extensions>true</extensions>"), pom());
    }

    @Test
    void removeUndoesAdd() throws IOException {
        writeUnwiredPom("");
        writeModuleInfo();
        String pom = pom();
        String moduleInfo = Files.readString(moduleInfo());
        edit(List.of("rest-cassini"), true);

        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini"), false);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome);
        assertEquals(pom, pom());
        assertEquals(moduleInfo, Files.readString(moduleInfo()));
        assertTrue(reporter.lines.contains("success: Removed rest-cassini"
                + " (io.vidocq.runtime.extensions.jakartaee:vidocq-runtime-cassini-rest-extension)"));
        assertTrue(reporter.lines.contains(
                "success: Unwired vidocq-runtime-cassini-rest-extension-codegen (annotationProcessorPaths)"));
    }

    /** Vidocq/vidocq#809: the id of an extension up to 0.4.0 still adds it, under its new id, and says so. */
    @Test
    void theFormerIdOfAnExtensionAddsItUnderItsNewId() throws IOException {
        writeUnwiredPom("");
        writeModuleInfo();

        ExtensionEditor.Outcome outcome = edit(List.of("cassini-rest"), true);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome);
        assertTrue(pom().contains("<artifactId>vidocq-runtime-cassini-rest-extension</artifactId>"), pom());
        assertTrue(Files.readString(moduleInfo()).contains("requires io.vidocq.runtime.extensions.jakartaee.cassini; // vidocq:rest-cassini"),
                Files.readString(moduleInfo()));
        assertTrue(reporter.lines.contains("note: cassini-rest is rest-cassini"), reporter.lines.toString());
    }

    /** Vidocq/vidocq#809: {@code health} names the one extension whose id starts with it. */
    @Test
    void theFunctionAloneAddsTheOneExtensionThatStartsWithIt() throws IOException {
        writePom("");

        assertTrue(edit(List.of("health"), true).succeeded());

        assertTrue(pom().contains("<artifactId>vidocq-runtime-knock-health-extension</artifactId>"), pom());
        assertTrue(reporter.lines.contains("note: health is health-knock"), reporter.lines.toString());
    }

    /**
     * Vidocq/vidocq#809: a project a CLI up to 0.4.0 edited has its module-info.java lines marked with the former id;
     * removing the extension, by either id, drops them.
     */
    @Test
    void removingAnExtensionDropsTheLinesMarkedWithItsFormerId() throws IOException {
        writeUnwiredPom("");
        writeModuleInfo();
        String moduleInfo = Files.readString(moduleInfo());
        edit(List.of("rest-cassini"), true);
        Files.writeString(moduleInfo(), Files.readString(moduleInfo()).replace("// vidocq:rest-cassini",
                "// vidocq:cassini-rest"));

        ExtensionEditor.Outcome outcome = edit(List.of("cassini-rest"), false);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome);
        assertEquals(moduleInfo, Files.readString(moduleInfo()));
        assertFalse(pom().contains("vidocq-runtime-cassini-rest-extension"), pom());
    }

    @Test
    void addingTwiceChangesNothing() throws IOException {
        writePom("");
        edit(List.of("rest-cassini"), true);
        String once = pom();

        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini"), true);

        assertEquals(new ExtensionEditor.Outcome(true, false, false), outcome);
        assertEquals(once, pom());
        assertTrue(reporter.lines.contains("note: • rest-cassini already present — skipped."), reporter.lines.toString());
    }

    @Test
    void removingAnAbsentExtensionWarns() throws IOException {
        writePom("");

        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini"), false);

        assertEquals(new ExtensionEditor.Outcome(true, false, false), outcome);
        assertTrue(reporter.lines.contains("warning: rest-cassini not found in pom.xml — skipped."));
    }

    /** BUG-20261024-04: an unknown id used to become a coordinate that does not exist. */
    @Test
    void anIdOutsideTheCatalogFailsWritesNothingAndNamesTheClosestIds() throws IOException {
        writePom("");
        String before = pom();

        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini", "mansart-persistence"), true);

        assertFalse(outcome.succeeded());
        assertEquals(before, pom());
        assertTrue(reporter.lines.contains("error: Invalid extension id 'mansart-persistence': not in the Vidocq"
                + " catalog. Did you mean: data-mansart, persistence-noether, pool-mansart, transactions-mansart? An"
                + " extension outside"
                + " the catalog is added as groupId:artifactId."), reporter.lines.toString());
    }

    @Test
    void anExplicitCoordinateOutsideTheCatalogIsAddedAsGiven() throws IOException {
        writePom("");

        edit(List.of("com.acme:acme-thing"), true);

        assertTrue(pom().contains("<groupId>com.acme</groupId>"), pom());
        assertTrue(pom().contains("<artifactId>acme-thing</artifactId>"), pom());
        assertTrue(reporter.lines.contains("note: ↳ not in the Vidocq catalog — added as given; verify the coordinate."),
                reporter.lines.toString());
    }

    /** BUG-20261024-02: a block that lists the Vauban indexer itself drops nothing, so nothing to warn about. */
    @Test
    void replacingPathsThatListTheIndexerDoNotWarn() throws IOException {
        writeUnwiredPom(REPLACING_PATHS.replaceFirst("<path>", INDEXER_THEN_PATH));

        edit(List.of("health-knock"), true);

        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("drops the Vauban indexer")),
                reporter.lines.toString());
    }

    /** BUG-20261023-02: wiring a codegen bundle makes a replacing block append to the parent's. */
    @Test
    void wiringACodegenBundleMakesReplacingPathsAppend() throws IOException {
        writeUnwiredPom(REPLACING_PATHS);

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<annotationProcessorPaths combine.children=\"append\">"), pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith(
                "success: annotationProcessorPaths now appends to the parent's")), reporter.lines.toString());
    }

    /**
     * BUG-20261023-02: an extension without a codegen bundle leaves a replacing block as is, and says so. Not Health,
     * which now brings the Config extension and its bundle (#829).
     */
    @Test
    void anExtensionWithoutCodegenWarnsAboutReplacingPaths() throws IOException {
        writeUnwiredPom(REPLACING_PATHS);

        edit(List.of("crac"), true);

        assertFalse(pom().contains("combine.children"), pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("warning:") && l.contains("drops the Vauban indexer")),
                reporter.lines.toString());
    }

    /** Before 0.4.0 the parent managed the runtime at {@code ${project.version}} (BUG-20261006-02). */
    @Test
    void underAParentBefore040TheParentVersionIsPinned() throws IOException {
        writePom("");
        Files.writeString(project.resolve("pom.xml"), pom().replace("9.9.9", "0.3.0"));

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<artifactId>vidocq-runtime-cassini-rest-extension</artifactId>\n"
                + "            <version>0.3.0</version>"), pom());
        assertTrue(pom().contains("<artifactId>vidocq-runtime-cassini-rest-extension-codegen</artifactId>\n"
                + "                            <version>0.3.0</version>"), pom());
    }

    /** Vidocq/vidocq#339: an application that keeps a parent of its own and imports the BOM gets no version. */
    @Test
    void aPomThatImportsTheBomGetsNoVersion() throws IOException {
        Files.writeString(project.resolve("pom.xml"), """
                <project>
                  <artifactId>demo</artifactId>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-bom</artifactId>
                        <version>0.4.0</version>
                        <type>pom</type>
                        <scope>import</scope>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """);

        edit(List.of("health-knock"), true);

        assertEquals(List.of("0.4.0", "3.15.0"), versions(pom()), pom());
    }

    @Test
    void theDefaultRuntimeVersionPinsWhatTheParentDoesNotGive() throws IOException {
        Files.writeString(project.resolve("pom.xml"), "<project>\n  <artifactId>demo</artifactId>\n</project>\n");

        edit(List.of("health-knock"), true);

        assertTrue(pom().contains("<version>1.2.3</version>"), pom());
    }

    @Test
    void aBlankIdFailsAndWritesNothing() throws IOException {
        writePom("");
        String before = pom();

        ExtensionEditor.Outcome outcome = edit(List.of(" "), true);

        assertFalse(outcome.succeeded());
        assertEquals(before, pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("error: Invalid extension id")),
                reporter.lines.toString());
    }

    @Test
    void aDirectoryWithoutPomFails() {
        ExtensionEditor.Outcome outcome = edit(List.of("rest-cassini"), true);

        assertFalse(outcome.succeeded());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("error: No pom.xml in ")),
                reporter.lines.toString());
    }

    /** Nothing reflects on the application package any more (Vidocq/vidocq#1241): adding Cassini opens nothing. */
    @Test
    void addingAnExtensionOpensNoApplicationPackage() throws IOException {
        writePom("");
        writeModuleInfo();
        Path pkg = Files.createDirectories(project.resolve("src/main/java/com/acme/demo"));
        Files.writeString(pkg.resolve("HelloResource.java"), "package com.acme.demo; class HelloResource {}");
        Files.createDirectories(project.resolve("src/main/java/com/acme/empty"));

        edit(List.of("rest-cassini", "data-mansart"), true);

        String source = Files.readString(moduleInfo());
        assertFalse(source.contains("opens "), source);
        assertTrue(source.contains("requires io.vidocq.runtime.extensions.jakartaee.cassini;"), source);
        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("opens ")), reporter.lines.toString());
    }

    /**
     * VDSMLT reads its migrations from the {@code db.migration} package: once the project has one, adding the
     * extension opens it, which {@code vidocq:check-module-info} asks for (BUG-20261030-11).
     */
    @Test
    void addingVDSMLTOpensTheMigrationPackageWhenItHoldsAMigration() throws IOException {
        writePom("");
        writeModuleInfo();
        Path migration = project.resolve("src/main/resources/db/migration/V1__init.sql");
        Files.createDirectories(migration.getParent());
        Files.writeString(migration, "create table book (id bigint primary key);\n");

        edit(List.of("migration-vdsmlt"), true);

        assertTrue(Files.readString(moduleInfo()).contains("opens db.migration; // vidocq:migration-vdsmlt"),
                Files.readString(moduleInfo()));
    }

    /**
     * Without a migration the package does not exist yet, and opening it alone would make the JVM refuse the module:
     * the edit creates the folder with a README, which keeps the package in the module, and opens it at once — no
     * second {@code extension add} once the first script is written (BUG-20261031-03).
     */
    @Test
    void addingVDSMLTWithoutMigrationCreatesTheFolderAndOpensIt() throws IOException {
        writePom("");
        writeModuleInfo();

        edit(List.of("migration-vdsmlt"), true);

        assertTrue(Files.readString(moduleInfo()).contains("opens db.migration; // vidocq:migration-vdsmlt"),
                Files.readString(moduleInfo()));
        assertTrue(Files.isRegularFile(project.resolve("src/main/resources/db/migration/README.md")));
        assertFalse(reporter.lines.stream().anyMatch(l -> l.startsWith("warning: ")), reporter.lines.toString());
    }

    /** Mansart Data reads its DataSource from the pool: adding it brings the pool, its dev service and driver. */
    @Test
    void addingMansartDataBringsThePoolItNeeds() throws IOException {
        writePom("");
        writeModuleInfo();

        edit(List.of("data-mansart"), true);

        String pom = pom();
        assertTrue(pom.contains("<artifactId>vidocq-runtime-mansart-pool-extension</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>postgresql</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>vidocq-runtime-devservice-postgres</artifactId>"), pom);
        assertTrue(reporter.lines.stream().anyMatch(l -> l.contains("pool-mansart") && l.contains("data-mansart needs")),
                reporter.lines.toString());
    }

    /** Removing Mansart Data keeps the pool, which works alone; the output says how to drop it too. */
    @Test
    void removingMansartDataKeepsThePoolAndSaysSo() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("data-mansart"), true);
        reporter.lines.clear();

        edit(List.of("data-mansart"), false);

        String pom = pom();
        assertFalse(pom.contains("<artifactId>vidocq-runtime-mansart-data-extension</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>vidocq-runtime-mansart-pool-extension</artifactId>"), pom);
        assertTrue(reporter.lines.stream().anyMatch(l -> l.contains("vidocq extension remove pool-mansart")),
                reporter.lines.toString());
    }

    /** Removing the pool while Mansart Data stays leaves it without a DataSource: the output warns. */
    @Test
    void removingThePoolMansartDataNeedsWarns() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("data-mansart"), true);
        reporter.lines.clear();

        edit(List.of("pool-mansart"), false);

        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("warning: ") && l.contains("data-mansart")),
                reporter.lines.toString());
    }

    /**
     * Vidocq/vidocq#925: Health requires an implementation of MicroProfile Config, not Ravel by name. Without one in the
     * project, the default comes along, and the output says why.
     */
    @Test
    void aMicroProfileExtensionBringsTheDefaultConfigImplementation() throws IOException {
        writePom("");
        writeModuleInfo();

        edit(List.of("health-knock"), true);

        assertTrue(pom().contains("<artifactId>vidocq-runtime-ravel-config-extension</artifactId>"), pom());
        assertTrue(reporter.lines.contains(
                        "note: config-ravel added too: health-knock needs an implementation of microprofile-config"),
                reporter.lines.toString());
    }

    /** An implementation the project declares meets the requirement: nothing more comes. */
    @Test
    void aDeclaredImplementationMeetsWhatAMicroProfileExtensionRequires() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("config-ravel"), true);
        reporter.lines.clear();

        edit(List.of("health-knock"), true);

        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("added too")), reporter.lines.toString());
        assertEquals(1, pom().split("<artifactId>vidocq-runtime-ravel-config-extension</artifactId>", -1).length - 1,
                pom());
    }

    /**
     * Removing a MicroProfile extension keeps the Config implementation without offering to drop it: the application
     * chose it, and the runtime does not start without one.
     */
    @Test
    void removingAMicroProfileExtensionSaysNothingOfTheConfigImplementation() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("health-knock"), true);
        reporter.lines.clear();

        edit(List.of("health-knock"), false);

        assertTrue(pom().contains("<artifactId>vidocq-runtime-ravel-config-extension</artifactId>"), pom());
        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("config-ravel")), reporter.lines.toString());
    }

    /** Removing the one implementation a MicroProfile extension needs warns, naming the capability. */
    @Test
    void removingTheConfigImplementationAMicroProfileExtensionNeedsWarns() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("health-knock"), true);
        reporter.lines.clear();

        edit(List.of("config-ravel"), false);

        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith(
                        "warning: health-knock needs an implementation of microprofile-config")),
                reporter.lines.toString());
    }

    /** An open module opens every package: VDSMLT's folder is created, and nothing claims an opens line. */
    @Test
    void addingVDSMLTToAnOpenModuleWritesNoOpensAndSaysNone() throws IOException {
        writePom("");
        Files.createDirectories(moduleInfo().getParent());
        Files.writeString(moduleInfo(), "open module com.acme.demo {\n}\n");

        edit(List.of("migration-vdsmlt"), true);

        String source = Files.readString(moduleInfo());
        assertTrue(source.contains("// vidocq:migration-vdsmlt"), source);
        assertFalse(source.contains("opens "), source);
        assertTrue(Files.isRegularFile(project.resolve("src/main/resources/db/migration/README.md")));
        assertFalse(Files.readString(project.resolve("src/main/resources/db/migration/README.md")).contains("opens"));
        assertFalse(reporter.lines.stream().anyMatch(l -> l.contains("opened in module-info.java")
                || l.contains("requires/opens")), reporter.lines.toString());
    }

    /** A folder that already holds a migration keeps it as it is: no README is added next to the scripts. */
    @Test
    void addingVDSMLTLeavesAFolderWithMigrationsAsItIs() throws IOException {
        writePom("");
        writeModuleInfo();
        Path migration = project.resolve("src/main/resources/db/migration/V1__init.sql");
        Files.createDirectories(migration.getParent());
        Files.writeString(migration, "create table book (id bigint primary key);\n");

        edit(List.of("migration-vdsmlt"), true);

        assertFalse(Files.exists(migration.resolveSibling("README.md")));
    }

    /** What adding VDSMLT made goes with it: the README nobody changed, and the folders it leaves empty. */
    @Test
    void removingVDSMLTRemovesTheFolderItMade() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("migration-vdsmlt"), true);

        edit(List.of("migration-vdsmlt"), false);

        assertFalse(Files.exists(project.resolve("src/main/resources/db")));
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("success: Removed src/main/resources/db/migration")),
                reporter.lines.toString());
    }

    /** A script is the application's: it stays, and the output says that nothing reads it any more. */
    @Test
    void removingVDSMLTKeepsTheMigrationsOfTheApplication() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("migration-vdsmlt"), true);
        Path folder = project.resolve("src/main/resources/db/migration");
        Files.writeString(folder.resolve("V1__init.sql"), "create table book (id bigint primary key);\n");

        edit(List.of("migration-vdsmlt"), false);

        assertTrue(Files.isRegularFile(folder.resolve("V1__init.sql")));
        assertFalse(Files.exists(folder.resolve("README.md")), "the one the extension wrote");
        assertFalse(Files.readString(moduleInfo()).contains("opens db.migration"));
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("note: ")
                && l.contains("src/main/resources/db/migration stays") && l.contains("opens db.migration;")),
                reporter.lines.toString());
    }

    @Test
    void removingVDSMLTKeepsAReadmeThatWasChanged() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("migration-vdsmlt"), true);
        Path readme = project.resolve("src/main/resources/db/migration/README.md");
        Files.writeString(readme, "# Our conventions\n");

        edit(List.of("migration-vdsmlt"), false);

        assertEquals("# Our conventions\n", Files.readString(readme));
    }

    /** The JVM refuses a module that opens a package without a file: a hand-written {@code opens} keeps the README. */
    @Test
    void removingVDSMLTKeepsThePackageTheModuleStillOpens() throws IOException {
        writePom("");
        Files.createDirectories(moduleInfo().getParent());
        Files.writeString(moduleInfo(), "module com.acme.demo {\n    opens db.migration;\n}\n");
        edit(List.of("migration-vdsmlt"), true);

        edit(List.of("migration-vdsmlt"), false);

        assertTrue(Files.readString(moduleInfo()).contains("opens db.migration;"), Files.readString(moduleInfo()));
        assertTrue(Files.isRegularFile(project.resolve("src/main/resources/db/migration/README.md")));
    }

    /** The plugin in the {@code pluginManagement} of the parent, as a multi-module build keeps its versions. */
    private static final String MANAGING_PARENT = """
            <project>
              <groupId>com.acme</groupId>
              <artifactId>shop-parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <build>
                <pluginManagement>
                  <plugins>
                    <plugin>
                      <groupId>io.vidocq.runtime</groupId>
                      <artifactId>vidocq-runtime-maven-plugin</artifactId>
                      <version>9.9.9</version>
                      <extensions>true</extensions>
                    </plugin>
                  </plugins>
                </pluginManagement>
              </build>
            </project>
            """;

    private static final String CHILD = """
            <project>
              <parent>
                <groupId>com.acme</groupId>
                <artifactId>shop-parent</artifactId>
                <version>1</version>
              </parent>
              <artifactId>shop</artifactId>
            %s</project>
            """;

    private void writeChild(String parent, String build) throws IOException {
        Files.writeString(project.resolve("pom.xml"), parent);
        project = Files.createDirectories(project.resolve("shop"));
        Files.writeString(project.resolve("pom.xml"), CHILD.formatted(build));
    }

    /** Maven warns of a plugin without a version, which no pom gives here (BUG-20261205-25). */
    @Test
    void theCompilerPluginGetsAVersionWhenNoPomGivesOne() throws IOException {
        writeChild(MANAGING_PARENT, "");
        String before = pom();

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<version>3.15.0</version> <!-- written by the Vidocq CLI -->"), pom());
        assertTrue(pom().contains("vidocq-runtime-cassini-rest-extension-codegen"), pom());

        edit(List.of("rest-cassini"), false);

        assertEquals(before, pom());
    }

    @Test
    void theCompilerPluginKeepsTheVersionOfTheParent() throws IOException {
        writeChild(MANAGING_PARENT.replace("</pluginManagement>", "</pluginManagement><plugins><plugin>"
                + "<artifactId>maven-compiler-plugin</artifactId><version>3.14.1</version></plugin></plugins>"), "");

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<artifactId>maven-compiler-plugin</artifactId>"), pom());
        assertFalse(pom().contains("3.15.0"), pom());
    }

    /** A parent that is neither on the disk nor in the local repository may manage it. */
    @Test
    void theCompilerPluginGetsNoVersionWhenAParentIsUnknown() throws IOException {
        Files.writeString(project.resolve("pom.xml"), CHILD.formatted("").replace("com.acme", "com.acme.nowhere"));

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<artifactId>maven-compiler-plugin</artifactId>"), pom());
        assertFalse(pom().contains("3.15.0"), pom());
    }

    /** The parent makes the plugin a build extension: declared without saying it, it wires the bundles itself. */
    @Test
    void noProcessorPathIsWrittenWhenTheParentMakesThePluginWireThem() throws IOException {
        writeChild(MANAGING_PARENT, """
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-maven-plugin</artifactId>
                      </plugin>
                    </plugins>
                  </build>
                """);

        edit(List.of("rest-cassini"), true);

        assertTrue(pom().contains("<artifactId>vidocq-runtime-cassini-rest-extension</artifactId>"), pom());
        assertFalse(pom().contains("maven-compiler-plugin"), pom());
    }

    private static final String BOM_IMPORT = """
              <dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>io.vidocq.runtime</groupId>
                    <artifactId>vidocq-runtime-bom</artifactId>
                    <version>9.9.9</version>
                    <type>pom</type>
                    <scope>import</scope>
                  </dependency>
                </dependencies>
              </dependencyManagement>
              <build>
            """;

    /** Maven versions a dependency and a processor path from the BOM the parent imports (BUG-20261205-82). */
    @Test
    void theBomOfTheParentVersionsTheExtension() throws IOException {
        writeChild(MANAGING_PARENT.replace("  <build>\n", BOM_IMPORT), "");

        edit(List.of("rest-cassini"), true);

        assertEquals(List.of("1", "3.15.0"), versions(pom()), "the parent's and the compiler plugin's: " + pom());
    }

    /** A BOM versions no dependency of a plugin: that one takes the version of the BOM, not the CLI's. */
    @Test
    void theDependencyOfThePluginHasTheVersionOfTheBomOfTheParent() throws IOException {
        writeChild(MANAGING_PARENT.replace("  <build>\n", BOM_IMPORT), "");

        edit(List.of("pool-mansart"), true);

        String plugin = pom().substring(pom().indexOf("<artifactId>vidocq-runtime-maven-plugin"));
        assertEquals(List.of("9.9.9"), versions(plugin), "the parent manages the plugin: " + pom());
        assertFalse(pom().contains("1.2.3"), pom());
    }

    @Test
    void thePluginIsDeclaredWithTheVersionOfTheBomWhenNoParentManagesIt() throws IOException {
        writeChild(MANAGING_PARENT.replace("  <build>\n", BOM_IMPORT).replace("pluginManagement", "unrelated"), "");

        edit(List.of("pool-mansart"), true);

        String plugin = pom().substring(pom().indexOf("<artifactId>vidocq-runtime-maven-plugin"));
        assertEquals(List.of("9.9.9", "9.9.9"), versions(plugin), pom());
        assertTrue(plugin.contains("<extensions>true</extensions>"), pom());
    }

    /** Without a BOM, an extension goes with the Vidocq the project is on, not with the CLI. */
    @Test
    void theExtensionHasTheVersionTheProjectIsOn() throws IOException {
        writeChild(MANAGING_PARENT, """
                  <dependencies>
                    <dependency>
                      <groupId>io.vidocq.runtime</groupId>
                      <artifactId>vidocq-runtime-core</artifactId>
                      <version>9.9.8</version>
                    </dependency>
                  </dependencies>
                """);

        edit(List.of("health-knock"), true);

        assertTrue(pom().contains("9.9.8"), pom());
        assertFalse(pom().contains("1.2.3"), pom());
    }

    /** {@code vidocq doctor --fix} wires the dev service of an extension added by hand: the same versions. */
    @Test
    void theDoctorWritesTheVersionOfTheBomOfTheParentOnThePlugin() throws IOException {
        writeChild(MANAGING_PARENT.replace("  <build>\n", BOM_IMPORT), """
                  <dependencies>
                    <dependency>
                      <groupId>io.vidocq.runtime.extensions.jakartaee</groupId>
                      <artifactId>vidocq-runtime-mansart-pool-extension</artifactId>
                    </dependency>
                  </dependencies>
                """);

        ProjectDoctor.fix(project, "1.2.3", reporter);

        String plugin = pom().substring(pom().indexOf("<artifactId>vidocq-runtime-maven-plugin"));
        assertEquals(List.of("9.9.9"), versions(plugin), pom());
    }

    private static List<String> versions(String pom) {
        return Pattern.compile("<version>(.*?)</version>").matcher(pom).results().map(m -> m.group(1)).toList();
    }

    private ExtensionEditor.Outcome edit(List<String> ids, boolean add) {
        return ExtensionEditor.edit(project, ids, add, "1.2.3", reporter);
    }

    private void writePom(String build) throws IOException {
        Files.writeString(project.resolve("pom.xml"), POM.formatted(build));
    }

    private void writeUnwiredPom(String build) throws IOException {
        Files.writeString(project.resolve("pom.xml"), UNWIRED_POM.formatted(build));
    }

    private void writeModuleInfo() throws IOException {
        Files.createDirectories(moduleInfo().getParent());
        Files.writeString(moduleInfo(), "module com.acme.demo {\n}\n");
    }

    private Path moduleInfo() {
        return project.resolve("src/main/java/module-info.java");
    }

    private String pom() throws IOException {
        return Files.readString(project.resolve("pom.xml"));
    }

    /** The dependency and the lines the 0.5 CLI wrote for {@code migration-flyway}, removed in 1.0.0. */
    private void writeFlywayProject() throws IOException {
        writePom("");
        Files.writeString(project.resolve("pom.xml"), PomEditor.add(pom(), new ExtensionCoordinate(
                "io.vidocq.runtime.extensions.essentials", "vidocq-runtime-flyway-migration-extension"), null).pom());
        writeModuleInfo();
        Files.writeString(moduleInfo(), """
                module com.acme.demo {
                    requires io.vidocq.runtime.extensions.essentials.migration.flyway; // vidocq:migration-flyway
                    opens db.migration; // vidocq:migration-flyway
                }
                """);
        Path script = project.resolve("src/main/resources/db/migration/V1__init.sql");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "create table book (id bigint primary key);\n");
    }

    /**
     * BUG-20270101-11: an extension removed from the catalog is still removed by its id, which the application's pom
     * and module-info.java name, with its directives; the scripts stay.
     */
    @Test
    void aRemovedExtensionIsRemovedByItsIdWithItsDirectives() throws IOException {
        writeFlywayProject();

        ExtensionEditor.Outcome outcome = edit(List.of("migration-flyway"), false);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome, reporter.lines.toString());
        assertFalse(pom().contains("vidocq-runtime-flyway-migration-extension"), pom());
        assertEquals("module com.acme.demo {\n}\n", Files.readString(moduleInfo()));
        assertTrue(Files.isRegularFile(project.resolve("src/main/resources/db/migration/V1__init.sql")));
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("note: migration-flyway was removed in 1.0.0")
                && l.contains("migration-vdsmlt")), reporter.lines.toString());
    }

    /** BUG-20270101-11: by its coordinate, the removal took the dependency and left the directives. */
    @Test
    void aRemovedExtensionRemovedByItsCoordinateTakesItsDirectives() throws IOException {
        writeFlywayProject();

        ExtensionEditor.Outcome outcome = edit(List.of(
                "io.vidocq.runtime.extensions.essentials:vidocq-runtime-flyway-migration-extension"), false);

        assertEquals(new ExtensionEditor.Outcome(true, true, true), outcome, reporter.lines.toString());
        assertEquals("module com.acme.demo {\n}\n", Files.readString(moduleInfo()));
    }

    /** Its former id of 0.4 names it too; adding it is still refused, with the extension to use instead. */
    @Test
    void aRemovedExtensionIsRemovedByItsFormerIdAndNeverAdded() throws IOException {
        writeFlywayProject();

        assertTrue(edit(List.of("flyway-migration"), false).succeeded(), reporter.lines.toString());
        assertFalse(pom().contains("vidocq-runtime-flyway-migration-extension"), pom());

        assertFalse(edit(List.of("migration-flyway"), true).succeeded());
        assertFalse(pom().contains("vidocq-runtime-flyway-migration-extension"), pom());
    }

    /** Its coordinate is refused too: 1.0.0 publishes no such artifact, and the output names what replaces it. */
    @Test
    void aRemovedExtensionIsNotAddedByItsCoordinate() throws IOException {
        writePom("");
        String pom = pom();

        assertFalse(edit(List.of("io.vidocq.runtime.extensions.essentials:vidocq-runtime-flyway-migration-extension"),
                true).succeeded());

        assertEquals(pom, pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("error: ") && l.contains("removed in 1.0.0")
                && l.contains("migration-vdsmlt")), reporter.lines.toString());
    }

    /**
     * Adding the pool to a project with Telemetry adds the JDBC spans glue that goes with both, and removing one of
     * them removes it (BUG-20261030-25).
     */
    @Test
    void theCompanionOfAPairComesAndGoesWithIt() throws IOException {
        writePom("");
        writeModuleInfo();
        edit(List.of("telemetry-humboldt"), true);
        assertFalse(pom().contains("vidocq-runtime-mansart-pool-telemetry-extension"), pom());

        edit(List.of("pool-mansart"), true);
        assertTrue(pom().contains("<artifactId>vidocq-runtime-mansart-pool-telemetry-extension</artifactId>"), pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("success: Added jdbc-telemetry")),
                reporter.lines.toString());

        edit(List.of("telemetry-humboldt"), false);
        assertFalse(pom().contains("vidocq-runtime-mansart-pool-telemetry-extension"), pom());
        assertTrue(pom().contains("<artifactId>vidocq-runtime-mansart-pool-extension</artifactId>"), pom());
    }

    /**
     * BUG-20261031-05, -06, -07: adding the pool brings what its dev service needs, so that {@code vidocq dev},
     * {@code vidocq test} and a plain {@code mvn test} get a database; removing it takes the providers away.
     */
    @Test
    void anExtensionWithADevServiceBringsWhatItNeeds() throws IOException {
        writePom("");
        writeModuleInfo();

        edit(List.of("pool-mansart"), true);

        DevServiceWiring.Declared declared = DevServiceWiring.Declared.of(pom());
        assertEquals(List.of(), DevServiceWiring.missing(List.of("pool-mansart"), declared), pom());
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("success: Wired vidocq-runtime-devservice-postgres")),
                reporter.lines.toString());

        edit(List.of("pool-mansart"), false);

        DevServiceWiring.Declared after = DevServiceWiring.Declared.of(pom());
        assertEquals(List.of(), after.plugin(), pom());
        assertFalse(after.scopes().containsKey(DevServiceWiring.JUNIT_HOST), pom());
    }

    /**
     * BUG-20270101-30: a pool whose configured URL names H2, in any file the dev service reads and under a profile,
     * gets neither the PostgreSQL dev service nor its driver from {@code extension add}, as from {@code doctor --fix}.
     */
    @Test
    void anH2PoolUrlKeepsThePostgresDevServiceOut() throws IOException {
        for (String file : List.of("src/main/resources/vidocq.properties",
                "src/main/resources/application.properties", "conf/vidocq.properties")) {
            for (String key : List.of("vidocq.pool.url", "%dev.vidocq.pool.url")) {
                writePom("");
                writeModuleInfo();
                Path config = project.resolve(file);
                Files.createDirectories(config.getParent());
                Files.writeString(config, key + "=jdbc:h2:mem:demo;DB_CLOSE_DELAY=-1\n");

                edit(List.of("data-mansart"), true);

                assertNoPostgresDevService(file + " " + key);
                assertTrue(reporter.lines.contains("note: ↳ No dev service for pool-mansart: its configured URL"
                        + " names another database."), reporter.lines.toString());
                reporter.lines.clear();
                Files.delete(config);
            }
        }
    }

    /** BUG-20270101-30: the repackaged H2 driver says another database, as the upstream {@code com.h2database:h2}. */
    @Test
    void theRepackagedH2DriverKeepsThePostgresDevServiceOut() throws IOException {
        for (ExtensionCoordinate h2 : List.of(
                new ExtensionCoordinate("io.vidocq.runtime.extensions.repackaged", "vidocq-runtime-h2-repackaged"),
                new ExtensionCoordinate("com.h2database", "h2"))) {
            writePom("");
            writeModuleInfo();
            Files.writeString(project.resolve("pom.xml"), PomEditor.add(pom(), h2, "1.2.3", "runtime").pom());

            edit(List.of("pool-mansart"), true);

            assertNoPostgresDevService(h2.toString());
        }
    }

    /** A PostgreSQL URL, or one the dev service cannot read, still gets the dev service and its driver. */
    @Test
    void aPostgresOrUnreadablePoolUrlStillWiresTheDevService() throws IOException {
        for (String url : List.of("jdbc:postgresql://localhost:5432/demo", "${DATABASE_URL}")) {
            writePom("");
            writeModuleInfo();
            Path config = project.resolve("src/main/resources/vidocq.properties");
            Files.createDirectories(config.getParent());
            Files.writeString(config, "vidocq.pool.url=" + url + "\n");

            edit(List.of("pool-mansart"), true);

            assertTrue(pom().contains("<artifactId>vidocq-runtime-devservice-postgres</artifactId>")
                    && pom().contains("<groupId>org.postgresql</groupId>"), url + ":\n" + pom());
        }
    }

    private void assertNoPostgresDevService(String what) throws IOException {
        String pom = pom();
        assertTrue(pom.contains("<artifactId>vidocq-runtime-mansart-pool-extension</artifactId>"), what + ":\n" + pom);
        assertFalse(pom.contains("vidocq-runtime-devservice-postgres") || pom.contains("<groupId>org.postgresql")
                || pom.contains(DevServiceWiring.JUNIT_HOST.artifactId()), what + ":\n" + pom);
    }

    /** BUG-20261031-09: the configuration Telemetry needs comes with it, and stays when it goes. */
    @Test
    void anExtensionWritesItsConfigurationOnceAndRemovingItLeavesIt() throws IOException {
        writePom("");
        writeModuleInfo();
        Path config = project.resolve("src/main/resources/vidocq.properties");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "vidocq.http.port=8080\n");

        edit(List.of("telemetry-humboldt"), true);

        String written = Files.readString(config);
        assertEquals("demo", PropertiesText.entries(written).get("otel.service.name"), written);
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("success: vidocq.properties")),
                reporter.lines.toString());

        edit(List.of("telemetry-humboldt"), false);

        assertEquals(written, Files.readString(config), "the application's configuration is its own");
    }
}

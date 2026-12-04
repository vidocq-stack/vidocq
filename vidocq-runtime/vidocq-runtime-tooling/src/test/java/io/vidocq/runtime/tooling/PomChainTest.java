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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The poms a project inherits from, where Maven finds them (Vidocq/vidocq#938). */
class PomChainTest {

    private static final String PLUGIN = "<build><plugins><plugin><groupId>io.vidocq.runtime</groupId>"
            + "<artifactId>vidocq-runtime-maven-plugin</artifactId></plugin></plugins></build>";

    @TempDir
    Path dir;

    private Path repository;
    private Path project;

    @BeforeEach
    void folders() throws IOException {
        repository = Files.createDirectories(dir.resolve("m2"));
        project = Files.createDirectories(dir.resolve("work/app"));
    }

    private static void write(Path file, String pom) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, pom);
    }

    private static String parent(String artifactId, String relativePath) {
        return "<parent><groupId>com.acme</groupId><artifactId>" + artifactId + "</artifactId><version>1</version>"
                + relativePath + "</parent>";
    }

    private static String pom(String artifactId, String content) {
        return "<project>" + content + "<artifactId>" + artifactId + "</artifactId></project>";
    }

    private void install(String artifactId, String content) throws IOException {
        write(repository.resolve("com/acme/" + artifactId + "/1/" + artifactId + "-1.pom"), pom(artifactId, content));
    }

    private PomChain read() throws IOException {
        return PomChain.read(project, repository);
    }

    @Test
    void aParentOfTheLocalRepositoryIsReadAndSoIsItsOwn() throws IOException {
        install("acme-parent", parent("acme-root", "<relativePath/>"));
        install("acme-root", "<groupId>com.acme</groupId>" + PLUGIN);
        write(project.resolve("pom.xml"), pom("app", parent("acme-parent", "<relativePath/>")));

        PomChain poms = read();

        assertEquals(3, poms.poms().size());
        assertTrue(poms.declaresPlugin());
        assertEquals(Optional.empty(), poms.unread());
        assertEquals(Optional.of("com.acme"), poms.groupId());
    }

    /** {@code ../pom.xml} is another project: Maven goes on to the repository, and so does the doctor. */
    @Test
    void theDirectoryAboveIsNoParentOnItsOwn() throws IOException {
        write(dir.resolve("work/pom.xml"), pom("another", PLUGIN));
        write(project.resolve("pom.xml"), pom("app", parent("acme-parent", "")));

        PomChain poms = read();

        assertFalse(poms.declaresPlugin());
        assertEquals(Optional.of("com.acme:acme-parent:1"), poms.unread());
        assertEquals(Optional.of("com.acme"), poms.groupId());
    }

    @Test
    void aRelativePathMayBeADirectory() throws IOException {
        write(dir.resolve("work/build/pom.xml"), pom("acme-parent",
                "<groupId>com.acme</groupId><properties><vidocq.mainModule>com.acme.app</vidocq.mainModule></properties>"));
        write(project.resolve("pom.xml"),
                pom("app", parent("acme-parent", "<relativePath>../build</relativePath>")));

        assertEquals(Optional.of("com.acme.app"), read().mainModule());
    }

    /** The project's own pom is the doctor's subject: one of another project only has to be read when it can be. */
    @Test
    void aPomThatCannotBeReadIsAsGoodAsAbsent() throws IOException {
        write(dir.resolve("work/pom.xml"), "<project><artifactId>acme-parent</artifactId><mod");
        write(project.resolve("pom.xml"), pom("app", parent("acme-parent", "")));
        assertEquals(Optional.of("com.acme:acme-parent:1"), read().unread());

        write(dir.resolve("work/pom.xml"), pom("acme-parent", "<modules><module>app</module><module>web</module></modules>"));
        Files.createDirectories(dir.resolve("work/web"));
        Files.write(dir.resolve("work/web/pom.xml"), ("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><project>"
                + "<artifactId>web</artifactId><name>\u00e9t\u00e9</name><dependencies><dependency>"
                + "<groupId>com.acme</groupId><artifactId>app</artifactId></dependency></dependencies></project>")
                .getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(Optional.of("web"), read().libraryOf());
    }

    /** Maven refuses two poms that are each other's parent; the doctor only has to come back. */
    @Test
    void aLoopOfParentsEnds() throws IOException {
        install("one", parent("two", "<relativePath/>"));
        install("two", parent("one", "<relativePath/>"));
        write(project.resolve("pom.xml"), pom("app", parent("one", "<relativePath/>")));

        assertFalse(read().declaresPlugin());
    }

    /** A module entry is a directory or a pom file, and may name nothing. */
    @Test
    void aLibraryIsTheOneASiblingDependsOn() throws IOException {
        write(dir.resolve("work/pom.xml"), "<project><groupId>com.acme</groupId><artifactId>root</artifactId><modules>"
                + "<module>gone</module><module>app</module><module>web/web.xml</module></modules></project>");
        write(dir.resolve("work/web/web.xml"), pom("web", "<dependencies><dependency><groupId>com.acme</groupId>"
                + "<artifactId>app</artifactId></dependency></dependencies>"));
        write(project.resolve("pom.xml"), pom("app", ""));

        assertEquals(Optional.of("web"), read().libraryOf());
        assertFalse(read().application());

        write(project.resolve("pom.xml"), pom("app", PLUGIN));
        assertEquals(Optional.empty(), read().libraryOf(), "it declares the plugin itself: it is an application");
        assertTrue(read().application());
    }

    @Test
    void aPluginManagedAsAnExtensionNeedsNeitherVersionNorExtensions() throws IOException {
        write(project.resolve("pom.xml"), pom("app", PLUGIN.replace("<plugins>", "<pluginManagement><plugins>")
                .replace("</plugins>", "</plugins></pluginManagement>")
                .replace("</plugin>", "<version>0.4.0</version><extensions>true</extensions></plugin>")));

        PomChain poms = read();

        assertFalse(poms.declaresPlugin());
        assertTrue(poms.managesPluginVersion());
        assertTrue(poms.managesPluginExtensions());
    }

    @Test
    void theLocalRepositoryIsTheOneOfTheSettings() throws IOException {
        assertEquals(dir.resolve("repository"), PomChain.localRepository(dir));

        Path settings = dir.resolve("settings.xml");
        Files.writeString(settings, "<settings><localRepository>/data/m2</localRepository></settings>");
        assertEquals(Path.of("/data/m2"), PomChain.localRepository(dir));

        Files.writeString(settings, "<settings><localRepository>${user.home}/m2</localRepository></settings>");
        assertEquals(Path.of(System.getProperty("user.home"), "m2"), PomChain.localRepository(dir));

        for (String unusable : List.of("<settings><localRepository>${env.M2}</localRepository></settings>",
                "<settings/>")) {
            Files.writeString(settings, unusable);
            assertEquals(dir.resolve("repository"), PomChain.localRepository(dir), unusable);
        }
    }
}

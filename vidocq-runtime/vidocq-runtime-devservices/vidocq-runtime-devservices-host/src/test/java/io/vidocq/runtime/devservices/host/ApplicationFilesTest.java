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
package io.vidocq.runtime.devservices.host;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link ApplicationFiles#allOf} answers every key of the files; {@link ApplicationFiles#of} still the dev ones only. */
class ApplicationFilesTest {

    @Test
    void allOfAnswersEveryKeyOfTheFilesAndOfStillOnlyTheDevOnes(@TempDir Path classes) throws Exception {
        Files.writeString(classes.resolve("vidocq.properties"),
                "vidocq.dev.postgres.port=55432\nvidocq.pool.url=jdbc:h2:mem:x\n");
        Files.writeString(classes.resolve("application.properties"), "vidocq.pool.audit.url=jdbc:mysql://h/db\n");

        Function<String, Optional<String>> all = ApplicationFiles.allOf(classes);
        assertEquals(Optional.of("jdbc:h2:mem:x"), all.apply("vidocq.pool.url"));
        assertEquals(Optional.of("jdbc:mysql://h/db"), all.apply("vidocq.pool.audit.url"));
        assertEquals(Optional.of("55432"), all.apply("vidocq.dev.postgres.port"));
        assertEquals(Optional.empty(), all.apply("absent.key"));

        Function<String, Optional<String>> dev = ApplicationFiles.of(classes);
        assertEquals(Optional.empty(), dev.apply("vidocq.pool.url"), "of(...) keeps its vidocq.dev. filter");
        assertEquals(Optional.of("55432"), dev.apply("vidocq.dev.postgres.port"));
    }

    /** A dev service reads a key set in both files as the application does: vidocq.properties wins (#829). */
    @Test
    void aKeyInBothFilesIsTheOneOfVidocqProperties(@TempDir Path classes) throws Exception {
        Files.writeString(classes.resolve("vidocq.properties"), "vidocq.dev.postgres.port=55432\n");
        Files.writeString(classes.resolve("application.properties"), "vidocq.dev.postgres.port=60000\n");

        assertEquals(Optional.of("55432"), ApplicationFiles.of(classes).apply("vidocq.dev.postgres.port"));
        assertEquals(Optional.of("55432"), ApplicationFiles.allOf(classes).apply("vidocq.dev.postgres.port"));
    }

    /** #166: on a tree not built yet, the source resources stand in for the classes directory. */
    @Test
    void withoutFilesInTheClassesTheSourceResourcesAnswer(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Path resources = Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(resources.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:h2:mem:src\n");

        assertEquals(Optional.of("jdbc:h2:mem:src"), ApplicationFiles.allOf(classes, resources).apply("vidocq.pool.url"));

        Files.writeString(classes.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:h2:mem:built\n");
        assertEquals(Optional.of("jdbc:h2:mem:built"),
                ApplicationFiles.allOf(classes, resources).apply("vidocq.pool.url"), "built: the classes win");
    }

    @Test
    void aClassesDirectoryWithoutFilesAnswersNothing(@TempDir Path classes) {
        assertEquals(Optional.empty(), ApplicationFiles.allOf(classes).apply("vidocq.pool.url"));
    }

    /** {@code vidocq run --config}: a service must not start for a database that file already names (BUG-20261205-20). */
    @Test
    void theFileTheApplicationIsGivenWinsOverItsOwn(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("classes"));
        Files.writeString(classes.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:h2:mem:own\n");
        Path named = Files.writeString(dir.resolve("staging.properties"),
                "vidocq.pool.url=jdbc:postgresql://staging/shop\nvidocq.dev.postgres.port=55432\n");
        Map<String, String> properties = Map.of("vidocq.config.file", named.toString());

        assertEquals(Optional.of("jdbc:postgresql://staging/shop"),
                ApplicationFiles.allOf(classes, properties).apply("vidocq.pool.url"));
        assertEquals(Optional.of("55432"), ApplicationFiles.of(classes, properties).apply("vidocq.dev.postgres.port"));
        assertEquals(Optional.empty(), ApplicationFiles.of(classes, properties).apply("vidocq.pool.url"));
    }

    /**
     * The application started in {@code project} reads {@code conf/vidocq.properties} there: a dev service must see the
     * database it names, and not start another one whose URL would win over it (BUG-20261205-93).
     */
    @Test
    void theConfDirectoryOfTheApplicationAnswers(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Files.writeString(classes.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:h2:mem:own\n");
        Path conf = Files.createDirectories(dir.resolve("conf"));
        Files.writeString(conf.resolve("vidocq.properties"),
                "vidocq.pool.url=jdbc:postgresql://conf/shop\nvidocq.dev.postgres.port=55432\n");

        assertEquals(Optional.of("jdbc:postgresql://conf/shop"),
                ApplicationFiles.allOf(classes, Map.of(), dir).apply("vidocq.pool.url"));
        assertEquals(Optional.of("55432"), ApplicationFiles.of(classes, Map.of(), dir).apply("vidocq.dev.postgres.port"));
    }

    /** A relative {@code vidocq.config.dir} is the application's, from the directory it is started in (BUG-20261205-93). */
    @Test
    void aRelativeConfigDirectoryIsResolvedFromTheApplication(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Path settings = Files.createDirectories(dir.resolve("settings"));
        Files.writeString(settings.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:postgresql://settings/shop\n");
        Map<String, String> properties = Map.of("vidocq.config.dir", "settings");

        assertEquals(Optional.of("jdbc:postgresql://settings/shop"),
                ApplicationFiles.allOf(classes, properties, dir).apply("vidocq.pool.url"));
    }

    /** A tree not built yet, started in {@code project}: the source resources, then {@code conf/} (BUG-20261205-93). */
    @Test
    void theConfDirectoryWinsOverTheSourceResources(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("target/classes"));
        Path resources = Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(resources.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:h2:mem:src\n");
        Path conf = Files.createDirectories(dir.resolve("conf"));
        Files.writeString(conf.resolve("vidocq.properties"), "vidocq.pool.url=jdbc:postgresql://conf/shop\n");

        assertEquals(Optional.of("jdbc:postgresql://conf/shop"),
                ApplicationFiles.allOf(classes, resources, Map.of(), dir).apply("vidocq.pool.url"));
    }
}

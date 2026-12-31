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
package io.vidocq.jakartaee.mansart.data.tests;

import io.vidocq.jakartaee.mansart.data.core.Generated;
import io.vidocq.jakartaee.mansart.data.processor.MansartProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An IDE compiles the changed sources only, over the output of the previous build (Eclipse, VS Code): the
 * {@code _MansartComponents} class of a package written again, its services file and the repositories index must still
 * hold the entities and repositories of the sources it did not compile, and drop those that are gone
 * (BUG-20261222-58).
 */
class IncrementalBuildTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.mansart.data.core.GeneratedComponents";
    private static final String INDEX = "META-INF/mansart-repositories.list";

    private static final String BOOK = """
            package demo;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;

            @Entity
            public class Book {
                @Id
                public Long id;
                public String title;
            }
            """;

    private static final String BOOKS = """
            package demo;

            import jakarta.data.repository.BasicRepository;
            import jakarta.data.repository.Repository;

            @Repository
            public interface Books extends BasicRepository<Book, Long> {
            }
            """;

    private static final String AUTHOR = """
            package demo;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;

            @Entity
            public class Author {
                @Id
                public Long id;
                public String name;
            }
            """;

    @TempDir
    Path out;

    @Test
    void aBuildOfOneEntityKeepsTheOthersOfItsPackage() throws Exception {
        var full = compile(List.of(), "demo.Book", BOOK, "demo.Books", BOOKS, "demo.Author", AUTHOR);

        var again = compile(List.of(full.classes()), "demo.Author", AUTHOR.replace("name;", "name; // edited"));

        String components = again.generatedSource("demo._MansartComponents");
        assertThat(components).contains("entity == demo.Book.class", "entity == demo.Author.class",
                "repository == demo.Books.class");
        assertThat(lines(again.classes(), SERVICES)).containsExactly("demo._MansartComponents");
        assertThat(lines(again.classes(), INDEX)).anyMatch(l -> l.startsWith("demo.Books="));
        try (var loader = new URLClassLoader(new URL[] {again.classes().toUri().toURL()},
                IncrementalBuildTest.class.getClassLoader())) {
            assertThat(Generated.model(loader.loadClass("demo.Book"))).as("the entity not compiled again").isNotNull();
        }
    }

    @Test
    void aRemovedRepositoryLeavesTheClassTheServicesAndTheIndex() throws Exception {
        var full = compile(List.of(), "demo.Book", BOOK, "demo.Books", BOOKS, "demo.Author", AUTHOR);
        // The IDE deletes a removed source's classes and the files a processor generated from it.
        try (Stream<Path> files = Files.list(full.classes().resolve("demo"))) {
            for (Path file : files.filter(f -> f.getFileName().toString().startsWith("Books")).toList()) {
                Files.delete(file);
            }
        }

        var again = compile(List.of(full.classes()), "demo.Author", AUTHOR);

        String components = again.generatedSource("demo._MansartComponents");
        assertThat(components).contains("entity == demo.Book.class").doesNotContain("demo.Books");
        assertThat(lines(again.classes(), INDEX)).noneMatch(l -> l.startsWith("demo.Books="));
    }

    @Test
    void aFullBuildReadsNothingBefore() throws Exception {
        var full = compile(List.of(), "demo.Book", BOOK, "demo.Books", BOOKS);

        assertThat(lines(full.classes(), SERVICES)).containsExactly("demo._MansartComponents");
        assertThat(full.generatedSource("demo._MansartComponents")).doesNotContain("demo.Author");
    }

    private InProcessCompilation.Result compile(List<Path> classPath, String... sources) throws IOException {
        var result = InProcessCompilation.compileInto(out, "classes", classPath, new MansartProcessor(), sources);
        assertThat(result.errors()).isEmpty();
        assertThat(result.success()).isTrue();
        return result;
    }

    private static List<String> lines(Path classes, String file) throws IOException {
        return Files.readAllLines(classes.resolve(file), StandardCharsets.UTF_8).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#")).toList();
    }
}

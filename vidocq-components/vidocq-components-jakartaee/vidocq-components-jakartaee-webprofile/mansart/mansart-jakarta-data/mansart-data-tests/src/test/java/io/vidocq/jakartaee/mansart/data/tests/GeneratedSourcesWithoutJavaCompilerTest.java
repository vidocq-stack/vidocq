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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sources the processor writes carry {@code @Generated} as a comment only: the annotation lives in the
 * {@code java.compiler} module, which an application module would otherwise have to read (#1241).
 */
class GeneratedSourcesWithoutJavaCompilerTest {

    private static final String MARKER = "// @Generated(\"io.vidocq.jakartaee.mansart.data.processor.MansartProcessor\")"
            + " commented to avoid require in module: the annotation lives in java.compiler";

    @TempDir
    Path out;

    @Test
    void noGeneratedSourceReadsJavaCompiler() throws IOException {
        var result = InProcessCompilation.compileSources(out,
                "shop.Book", """
                        package shop;

                        @jakarta.persistence.Entity
                        public class Book {
                            @jakarta.persistence.Id
                            public Long id;
                            public String title;
                        }
                        """,
                "shop.Books", """
                        package shop;

                        @jakarta.data.repository.Repository
                        public interface Books extends jakarta.data.repository.BasicRepository<Book, Long> {
                        }
                        """);
        assertThat(result.errors()).isEmpty();

        List<Path> sources = new ArrayList<>();
        try (var walk = Files.walk(result.generated())) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
        }
        assertThat(sources).extracting(p -> p.getFileName().toString())
                .contains("_Book.java", "BooksImpl.java", "_MansartComponents.java");
        for (Path source : sources) {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            assertThat(text).as(source.toString())
                    .doesNotContain("javax.annotation.processing")
                    .contains(MARKER);
        }
    }
}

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

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** A {@code @Query} that cannot be run as written stops the compilation with a message that says why. */
class JdqlRefusedQueryCompileTest {

    @TempDir
    Path out;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "WHERE title = ?0           | Positional parameters count from 1: ?0",
            "WHERE title = ?99999999999 | Positional parameter out of range: ?99999999999",
            "WHERE title = ?2           | ?2 names no parameter of the method",
            "SELECT this DELETE FROM Book | An UPDATE or a DELETE cannot follow a SELECT clause",
            "SELECT COUNT(this) UPDATE Book SET title = ?1 | An UPDATE or a DELETE cannot follow a SELECT clause",
            "WHERE title..length = ?1   | Invalid path: title..length",
            "WHERE title <> id          | Attributes cannot be compared with each other: id"
    })
    void refusesTheQuery(String jdql, String message) throws IOException {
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

                        import jakarta.data.repository.Query;
                        import java.util.List;

                        @jakarta.data.repository.Repository
                        public interface Books extends jakarta.data.repository.BasicRepository<Book, Long> {
                            @Query("%s")
                            List<Book> titled(String title);
                        }
                        """.formatted(jdql));

        assertThat(result.success()).isFalse();
        assertThat(result.errors()).anySatisfy(error -> assertThat(error).contains(message));
    }
}

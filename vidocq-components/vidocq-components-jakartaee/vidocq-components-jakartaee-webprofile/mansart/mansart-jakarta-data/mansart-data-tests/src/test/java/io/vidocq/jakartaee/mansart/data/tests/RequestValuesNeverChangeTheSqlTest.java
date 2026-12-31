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

import io.vidocq.jakartaee.mansart.data.core.MansartData;
import io.vidocq.jakartaee.mansart.data.core.MansartDataException;
import jakarta.data.Order;
import jakarta.data.Sort;
import jakarta.data.page.PageRequest;
import jakarta.data.repository.BasicRepository;
import jakarta.data.repository.Query;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A value that reaches a repository from a request (quotes, a comment, a statement separator, backslashes, a NUL
 * character) is bound as a value and never becomes SQL, and a sort the caller names must be an attribute of the
 * entity (Vidocq/vidocq#277). Every case runs through both implementations of the repository: the class the
 * annotation processor generated and the run-time proxy.
 */
class RequestValuesNeverChangeTheSqlTest {

    private static final String PLAIN = "Plain Name";
    private static final String QUOTED_LITERAL = "x' OR '1'='1'; --";

    /** Values stored as names: each must find its own row, and only it. */
    private static final List<String> HOSTILE = List.of(
            "' OR 1=1 --",
            "x'; DROP TABLE monikers; --",
            "a'' OR ''a''=''a",
            "\" OR \"\"=\"",
            "back\\slash\\' OR 1=1 --",
            "nul\u0000byte' OR 1=1 --",
            "; DELETE FROM monikers",
            "%' OR name LIKE '%",
            QUOTED_LITERAL);

    /** Values stored nowhere: an injection would return rows. */
    private static final List<String> ABSENT = List.of(
            "' OR '1'='1",
            "' OR 1=1 --",
            "x' UNION SELECT id, name FROM monikers --");

    /** Sort properties that are no attribute of {@link Moniker}. */
    private static final List<String> HOSTILE_SORTS = List.of(
            "name; DROP TABLE monikers",
            "x) OR (1=1",
            "name DESC, (SELECT 1)",
            "id -- ",
            "name\u0000");

    private static DataSource dataSource;
    private static MansartData data;

    @BeforeAll
    static void initStack() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mansart-hostile-values;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        dataSource = ds;
        data = MansartData.builder().dataSource(ds).build();
    }

    static Stream<Named<HostileInputMonikers>> repositories() {
        return Stream.of(
                Named.of("annotation processor", data.repository(HostileInputMonikers.class)),
                Named.of("runtime proxy", data.runtimeRepository(HostileInputMonikers.class)));
    }

    /** Every lookup that takes a name from its caller. */
    static Stream<Named<BiFunction<HostileInputMonikers, String, List<Moniker>>>> lookups() {
        return Stream.of(
                Named.of("query by method name", HostileInputMonikers::findByName),
                Named.of("@Find", HostileInputMonikers::named),
                Named.of("@Query named parameter", HostileInputMonikers::queried),
                Named.of("@Query positional parameter", HostileInputMonikers::positional));
    }

    static Stream<Arguments> repositoriesAndLookups() {
        return repositories().flatMap(r -> lookups().map(l -> Arguments.of(r, l)));
    }

    static Stream<Arguments> repositoriesAndHostileSorts() {
        return repositories().flatMap(r -> HOSTILE_SORTS.stream().map(s -> Arguments.of(r, s)));
    }

    @BeforeEach
    void resetSchema() throws Exception {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS monikers");
            s.execute("CREATE TABLE monikers ("
                    + "  id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,"
                    + "  name VARCHAR(200) NOT NULL"
                    + ")");
        }
        HostileInputMonikers repo = data.repository(HostileInputMonikers.class);
        repo.save(named(PLAIN));
        for (String value : HOSTILE) {
            repo.save(named(value));
        }
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("repositoriesAndLookups")
    void aStoredValueFindsItsOwnRowOnly(HostileInputMonikers repo,
                                        BiFunction<HostileInputMonikers, String, List<Moniker>> lookup)
            throws Exception {
        for (String value : HOSTILE) {
            assertThat(lookup.apply(repo, value)).as("lookup of %s", value)
                    .extracting(Moniker::getName).containsExactly(value);
        }
        assertThat(rowCount()).isEqualTo(HOSTILE.size() + 1);
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("repositoriesAndLookups")
    void aValueStoredNowhereFindsNothing(HostileInputMonikers repo,
                                         BiFunction<HostileInputMonikers, String, List<Moniker>> lookup)
            throws Exception {
        HostileInputMonikers writer = data.repository(HostileInputMonikers.class);
        writer.findByName("' OR 1=1 --").forEach(writer::delete);

        for (String value : ABSENT) {
            assertThat(lookup.apply(repo, value)).as("lookup of %s", value).isEmpty();
        }
        assertThat(rowCount()).isEqualTo(HOSTILE.size());
    }

    /**
     * A string literal of a JDQL statement is bound as one value. Only the run-time parser reads string literals:
     * the annotation processor refuses them when it compiles the repository, so this repository is not a
     * {@code @Repository} and only the run-time proxy implements it.
     */
    public interface LiteralMonikers extends BasicRepository<Moniker, Long> {

        @Query("WHERE name = 'x'' OR ''1''=''1''; --'")
        List<Moniker> literal();
    }

    @Test
    void aJdqlStringLiteralIsBoundAsOneValue() {
        assertThat(data.runtimeRepository(LiteralMonikers.class).literal())
                .extracting(Moniker::getName).containsExactly(QUOTED_LITERAL);
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("repositoriesAndHostileSorts")
    void aSortOnNoAttributeIsRefused(HostileInputMonikers repo, String property) throws Exception {
        assertRefused(() -> repo.sorted("%", Sort.asc(property)), property);
        assertRefused(() -> repo.ordered("%", Order.by(Sort.desc(property))), property);
        assertRefused(() -> repo.findByNameLike("%", Order.by(Sort.asc("name"), Sort.desc(property))), property);
        assertRefused(() -> repo.findAll(PageRequest.ofSize(5), Order.by(Sort.desc(property))), property);
        assertThat(rowCount()).isEqualTo(HOSTILE.size() + 1);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repositories")
    void aSortOnAnAttributeOrders(HostileInputMonikers repo) {
        List<String> ascending = new ArrayList<>(HOSTILE);
        ascending.add(PLAIN);
        Collections.sort(ascending);
        List<String> descending = new ArrayList<>(ascending);
        Collections.reverse(descending);

        assertThat(repo.sorted("%", Sort.asc("name"))).extracting(Moniker::getName).containsExactlyElementsOf(ascending);
        assertThat(repo.sorted("%", Sort.desc("name"))).extracting(Moniker::getName)
                .containsExactlyElementsOf(descending);
        assertThat(repo.ordered("%", Order.by(Sort.desc("name")))).extracting(Moniker::getName)
                .containsExactlyElementsOf(descending);
        assertThat(repo.findByNameLike("%", Order.by(Sort.desc("name")))).extracting(Moniker::getName)
                .containsExactlyElementsOf(descending);
        assertThat(repo.findAll(PageRequest.ofSize(2), Order.by(Sort.desc("name"))).content())
                .extracting(Moniker::getName).containsExactlyElementsOf(descending.subList(0, 2));
    }

    private static void assertRefused(ThrowingCallable call, String property) {
        assertThatThrownBy(call)
                .isInstanceOf(MansartDataException.class)
                .hasMessageContaining(property);
    }

    private static int rowCount() throws Exception {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM monikers")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static Moniker named(String name) {
        Moniker a = new Moniker();
        a.setName(name);
        return a;
    }
}

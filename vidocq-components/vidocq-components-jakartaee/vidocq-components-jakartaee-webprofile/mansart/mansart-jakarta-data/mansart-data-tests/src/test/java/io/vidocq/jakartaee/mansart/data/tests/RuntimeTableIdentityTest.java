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
import io.vidocq.jakartaee.mansart.data.core.RepositoryRuntime;
import io.vidocq.jakartaee.mansart.data.core.RuntimeEntityModelBuilder;
import io.vidocq.jakartaee.mansart.data.dialect.EntityModel;
import jakarta.data.exceptions.DataException;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BUG-20261229-51: the table Mansart creates for a repository served at run time had no identity on a
 * {@code @GeneratedValue} id, which its own INSERT leaves to the database: no row could be inserted.
 */
class RuntimeTableIdentityTest {

    static class LongKey {
        @Id @GeneratedValue Long id;
        String label = "long";
        LongKey() { /* JPA no-arg constructor */ }
    }

    static class IntKey {
        @Id @GeneratedValue Integer id;
        String label = "int";
        IntKey() { /* JPA no-arg constructor */ }
    }

    static class ShortKey {
        @Id @GeneratedValue Short id;
        String label = "short";
        ShortKey() { /* JPA no-arg constructor */ }
    }

    static class AssignedKey {
        @Id Long id;
        String label = "assigned";
        AssignedKey() { /* JPA no-arg constructor */ }
    }

    /** A database without any table: Mansart creates them. */
    private static MansartData emptyDatabase(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mansart-identity-" + name + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        return MansartData.builder().dataSource(ds).build();
    }

    @Test
    void aRunTimeRepositoryInsertsIntoTheTableItCreated() {
        DefaultNoteLog notes = emptyDatabase("repository").runtimeRepository(DefaultNoteLog.class);
        RoutedNote first = new RoutedNote();
        first.setText("first");
        RoutedNote second = new RoutedNote();
        second.setText("second");

        Long firstId = notes.add(first).getId();
        Long secondId = notes.add(second).getId();

        assertThat(firstId).isNotNull();
        assertThat(secondId).isNotNull().isNotEqualTo(firstId);
        assertThat(notes.all()).extracting(RoutedNote::getText).containsExactlyInAnyOrder("first", "second");
    }

    @ParameterizedTest
    @ValueSource(classes = {LongKey.class, IntKey.class, ShortKey.class})
    void everyIntegerKeyIsNumberedByTheDatabase(Class<?> entity) throws Exception {
        assertThat(insertedCount(entity)).isEqualTo(1);
    }

    @Test
    void anAssignedKeyIsStillAskedOfTheApplication() {
        assertThatThrownBy(() -> insertedCount(AssignedKey.class))
                .isInstanceOf(DataException.class).hasMessageContaining("NULL not allowed for column \"ID\"");
    }

    private static <E> long insertedCount(Class<E> entity) throws Exception {
        RepositoryRuntime runtime = emptyDatabase(entity.getSimpleName()).runtime();
        EntityModel<E> model = RuntimeEntityModelBuilder.build(entity);
        runtime.ensureTable(model);
        runtime.insertStrict(model, entity.getDeclaredConstructor().newInstance());
        return runtime.count(model);
    }
}

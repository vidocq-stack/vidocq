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
import jakarta.data.exceptions.OptimisticLockingFailureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An entity whose table has no column but its id is saved, inserted and updated like any other (Vidocq/vidocq#1471):
 * the same tests on each database.
 */
abstract class IdOnlyEntityContract {

    private KeywordRepository keywords;
    private CartRepository carts;

    /** The database under test. */
    abstract DataSource dataSource();

    @BeforeEach
    void createTables() throws SQLException {
        try (Connection c = dataSource().getConnection(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS keywords");
            s.execute("DROP TABLE IF EXISTS carts");
            s.execute("CREATE TABLE keywords (word VARCHAR(200) PRIMARY KEY)");
            // ALWAYS: the database refuses a statement that writes the id itself, even with the value it has.
            s.execute("CREATE TABLE carts (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
        }
        MansartData data = MansartData.builder().dataSource(dataSource()).build();
        keywords = data.repository(KeywordRepository.class);
        carts = data.repository(CartRepository.class);
    }

    @Test
    void savingItAgainLeavesTheRowAsItIs() {
        Keyword keyword = new Keyword();
        keyword.setWord("cipher");

        assertThat(keywords.save(keyword)).isSameAs(keyword);
        assertThat(keywords.save(keyword)).isSameAs(keyword);

        assertThat(keywords.findAll()).extracting(Keyword::getWord).containsExactly("cipher");
    }

    @Test
    void savingOrInsertingItWithoutAnIdGeneratesOne() {
        Cart saved = carts.save(new Cart());
        Cart inserted = carts.insert(new Cart());

        assertThat(saved.getId()).isNotNull();
        assertThat(inserted.getId()).isNotNull();
        assertThat(carts.findAll()).extracting(Cart::getId)
                .containsExactlyInAnyOrder(saved.getId(), inserted.getId());
    }

    @Test
    void updatingItSucceedsWhenTheRowExists() {
        Cart cart = carts.save(new Cart());

        assertThat(carts.update(cart)).isSameAs(cart);

        assertThat(carts.findAll()).extracting(Cart::getId).containsExactly(cart.getId());
    }

    @Test
    void updatingItIsRefusedWhenTheRowDoesNotExist() {
        Cart cart = new Cart();
        cart.setId(-1L);

        assertThatThrownBy(() -> carts.update(cart))
                .isInstanceOf(OptimisticLockingFailureException.class)
                .hasMessage("No row matched id=-1 for Cart");
        assertThat(carts.findAll()).isEmpty();
    }
}

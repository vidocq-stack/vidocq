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
package io.vidocq.jakartaee.mansart.data.dialect.postgresql;

import io.vidocq.jakartaee.mansart.data.dialect.Attribute;
import io.vidocq.jakartaee.mansart.data.dialect.EntityModel;
import io.vidocq.jakartaee.mansart.data.dialect.attribute.IdAttribute;
import io.vidocq.jakartaee.mansart.data.dialect.attribute.TextAttribute;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** The upsert {@link PostgresqlDialect} generates, with and without a column to update on a conflict. */
class PostgresqlUpsertTest {

    private static final IdAttribute<Keyword, String> WORD =
            new IdAttribute<>("word", "word", String.class, Keyword.class, false, null, null);

    @Test
    void anEntityWithOnlyAnIdLeavesTheExistingRowAsItIs() {
        assertThat(upsert(List.of(WORD))).isEqualTo(
                "INSERT INTO keywords (word) VALUES (?) ON CONFLICT (word) DO NOTHING");
    }

    @Test
    void theOtherColumnsAreUpdatedOnTheIdConflict() {
        assertThat(upsert(List.of(text("label"), WORD, text("origin")))).isEqualTo(
                "INSERT INTO keywords (label, word, origin) VALUES (?, ?, ?) "
                        + "ON CONFLICT (word) DO UPDATE SET label = EXCLUDED.label, origin = EXCLUDED.origin");
    }

    private static String upsert(List<Attribute<Keyword, ?>> attributes) {
        return new PostgresqlDialect().merge(new EntityModel<>(
                Keyword.class, "keywords", "", WORD, Optional.empty(), attributes, null)).sql();
    }

    private static TextAttribute<Keyword> text(String name) {
        return new TextAttribute<>(name, name, Keyword.class, true, false, 255, null, null);
    }

    /** Names the entity type: the SQL is generated from the model alone. */
    private static final class Keyword { }
}

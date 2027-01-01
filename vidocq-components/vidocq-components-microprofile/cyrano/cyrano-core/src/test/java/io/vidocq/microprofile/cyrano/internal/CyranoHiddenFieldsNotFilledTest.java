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
package io.vidocq.microprofile.cyrano.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.json.bind.annotation.JsonbTransient;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The private fields that the client fills from a response although JSON-B leaves them alone are those the class does
 * not hide: a {@code transient} field, a field whose getter or setter is {@code @JsonbTransient}, is never written from
 * the body.
 */
class CyranoHiddenFieldsNotFilledTest {

    public static class Reading {
        private String label;
        private transient String cache;
        private String hiddenByGetter;
        private String hiddenBySetter;
        private int count;

        @JsonbTransient public String getHiddenByGetter() { return hiddenByGetter; }
        @JsonbTransient public void sethiddenBySetter(String v) { hiddenBySetter = v; }
        @JsonbTransient public String getHiddenBySetter() { return hiddenBySetter; }
        public String label() { return label; }
        public int count() { return count; }
        public String cache() { return cache; }
    }

    @Test
    void onlyTheFieldsTheClassDoesNotHideAreFilled() {
        List<String> names = CyranoInvocationHandler.fieldPatchesOf(Reading.class).stream()
                .map(CyranoInvocationHandler.FieldPatch::jsonName).sorted().toList();
        assertEquals(List.of("count", "label"), names);
    }
}

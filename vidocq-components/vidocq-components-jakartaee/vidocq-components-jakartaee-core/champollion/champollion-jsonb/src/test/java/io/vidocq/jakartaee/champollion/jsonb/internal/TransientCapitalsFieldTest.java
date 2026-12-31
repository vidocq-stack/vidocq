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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.annotation.JsonbTransient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A {@code @JsonbTransient} or {@code transient} field hides its accessors when its name starts with two capitals
 * ({@code SSN}, {@code PIN}, {@code URL}): the accessors {@code getSSN} and {@code setSSN} belong to the property
 * {@code SSN} by the java.beans rule, and so to that field (BUG-20261219-32).
 */
class TransientCapitalsFieldTest {

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    /** The names are the point of the test: fields named like their java.beans property, two capitals first. */
    @SuppressWarnings("java:S116")
    public static class Account {
        public String name = "n";
        @JsonbTransient private String SSN = "kept";
        private transient String PIN = "kept";
        private transient String URL = "kept";
        private transient String uRL2 = "kept";

        public String getSSN() { return SSN; }
        public void setSSN(String v) { SSN = v; }
        public String getPIN() { return PIN; }
        public void setPIN(String v) { PIN = v; }
        public String getURL() { return URL; }
        public void setURL(String v) { URL = v; }
        public String getURL2() { return uRL2; }
        public void setURL2(String v) { uRL2 = v; }

        String ssn() { return SSN; }
        String pin() { return PIN; }
        String url() { return URL; }
    }

    @Test
    void a_setter_of_a_hidden_field_is_not_reachable_from_json() {
        Account a = jsonb.fromJson(
                "{\"name\":\"x\",\"sSN\":\"w\",\"SSN\":\"w\",\"pIN\":\"w\",\"PIN\":\"w\",\"uRL\":\"w\",\"URL\":\"w\"}",
                Account.class);
        assertEquals("x", a.name);
        assertEquals("kept", a.ssn());
        assertEquals("kept", a.pin());
        assertEquals("kept", a.url());
    }

    @Test
    void a_getter_of_a_hidden_field_is_not_written_to_json() {
        String json = jsonb.toJson(new Account());
        assertFalse(json.contains("SSN") || json.contains("sSN"), json);
        assertFalse(json.contains("PIN") || json.contains("pIN"), json);
        assertFalse(json.contains("URL") || json.contains("uRL"), json);
    }
}

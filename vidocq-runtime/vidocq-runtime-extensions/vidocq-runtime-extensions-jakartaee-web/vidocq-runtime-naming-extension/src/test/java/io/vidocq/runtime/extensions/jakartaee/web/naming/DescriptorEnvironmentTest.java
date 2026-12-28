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
package io.vidocq.runtime.extensions.jakartaee.web.naming;

import io.vidocq.runtime.extensions.jakartaee.web.naming.DescriptorEnvironment.Declared;
import io.vidocq.runtime.extensions.jakartaee.web.naming.DescriptorEnvironment.Reference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the environment elements of the descriptors say, as {@code java:} names. */
class DescriptorEnvironmentTest {

    private static DescriptorEnvironment of(Declared... elements) {
        return DescriptorEnvironment.of(List.of(elements), DescriptorEnvironmentTest.class.getClassLoader());
    }

    private static Declared entry(String name, String type, String value) {
        return new Declared("env-entry", name, type, value, null);
    }

    private static Declared link(String element, String name, String target) {
        return new Declared(element, name, null, null, target);
    }

    static Stream<Arguments> values() {
        return Stream.of(
                Arguments.of("java.lang.String", " a b ", " a b "), Arguments.of("java.lang.String", "", ""),
                Arguments.of("java.lang.Character", "c", 'c'), Arguments.of("java.lang.Character", " ", ' '),
                Arguments.of("java.lang.Byte", " 8 ", (byte) 8), Arguments.of("java.lang.Short", "8", (short) 8),
                Arguments.of("java.lang.Integer", "8", 8), Arguments.of("java.lang.Long", "8", 8L),
                Arguments.of("java.lang.Float", "8", 8f), Arguments.of("java.lang.Double", "8", 8d),
                Arguments.of("java.lang.Boolean", " truE ", true), Arguments.of("java.lang.Boolean", "yes", false),
                Arguments.of("java.lang.Class", "java.lang.Integer", Integer.class),
                Arguments.of("java.util.concurrent.TimeUnit", "SECONDS", TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @MethodSource("values")
    void anEntryHasTheValueOfItsType(String type, String written, Object value) {
        assertEquals(Map.of("java:comp/env/limit", value), of(entry("limit", type, written)).values());
    }

    @ParameterizedTest
    @CsvSource({"java.lang.Integer, s3cret", "java.lang.Character, s3cret", "java.lang.Class, s3cret",
        "java.util.concurrent.TimeUnit, s3cret", "java.util.List, s3cret", "no.such.Type, s3cret", ", s3cret"})
    void aValueItsTypeDoesNotHaveFailsWithoutBeingQuoted(String type, String written) {
        var entry = entry("limit", type, written);
        var e = assertThrows(IllegalStateException.class, () -> of(entry));
        assertTrue(e.getMessage().contains("<env-entry> 'limit'"), e.getMessage());
        assertFalse(e.getMessage().contains(written), e.getMessage());
    }

    @Test
    void anEntryWithoutValueIsNotAnsweredButIsChecked() {
        var environment = of(entry("limit", "java.lang.Integer", null));
        assertFalse(environment.answers("java:comp/env/limit"));
        assertEquals(List.of(new Reference("env-entry", "java:comp/env/limit")), environment.references());
    }

    @Test
    void aLookupNameIsALinkWhateverTheReference() {
        var environment = of(link("resource-ref", "jdbc/orders", "java:comp/env/orders"),
                link("env-entry", "java:app/env/limit", "java:comp/env/limit"));
        assertEquals(Map.of("java:comp/env/jdbc/orders", "java:comp/env/orders",
                "java:app/env/limit", "java:comp/env/limit"), environment.links());
        assertTrue(environment.answers("java:comp/env/jdbc/orders"));
    }

    /** The pool is under java:comp/env by its name without the namespace: any other name of it is a link there. */
    @Test
    void aDataSourceOutsideCompEnvIsALinkToItsPool() {
        var environment = of(link("data-source", "java:app/jdbc/orders", null), link("data-source", "jdbc/audit", null),
                link("data-source", "java:comp/env/jdbc/main", null), link("mail-session", "java:app/mail", null));

        assertEquals(Map.of("java:app/jdbc/orders", "java:comp/env/jdbc/orders"), environment.pools());
        assertFalse(environment.answers("java:app/jdbc/orders"), "the pool answers it, through the transactions");
        assertEquals(4, environment.references().size(), "each is looked up at start");
    }

    @Test
    void anElementOfAnotherKindIsCheckedOnly() {
        var environment = of(link("ejb-ref", "ejb/cart", "java:global/cart"));
        assertEquals(Map.of(), environment.links());
        assertEquals(List.of(new Reference("ejb-ref", "java:comp/env/ejb/cart")), environment.references());
    }

    @Test
    void thePersistenceReferencesAndTheMessageDestinationsAreLeftOut() {
        assertEquals(DescriptorEnvironment.EMPTY, of(entry("a", null, null).as("persistence-unit-ref"),
                entry("b", null, null).as("persistence-context-ref"), entry("c", null, null).as("message-destination")));
    }

    @Test
    void theLifecycleCallbacksAreKeptApart() {
        var environment = of(entry("a.B.init", null, null).as("post-construct"));
        assertEquals(List.of(), environment.references());
        assertEquals(List.of(new Reference("post-construct", "a.B.init")), environment.callbacks());
    }

    @Test
    void linksThatLoopFail() {
        var a = link("resource-ref", "a", "java:comp/env/b");
        var b = link("resource-ref", "b", "java:comp/env/a");
        var e = assertThrows(IllegalStateException.class, () -> of(a, b));
        assertTrue(e.getMessage().contains("java:comp/env/a -> java:comp/env/b -> java:comp/env/a"), e.getMessage());
    }

    @Test
    void aNameOutsideTheNamespacesFails() {
        var wrong = entry("java:nowhere/a", "java.lang.String", "x");
        var e = assertThrows(IllegalStateException.class, () -> of(wrong));
        assertTrue(e.getMessage().contains("java:nowhere/a"), e.getMessage());
    }
}

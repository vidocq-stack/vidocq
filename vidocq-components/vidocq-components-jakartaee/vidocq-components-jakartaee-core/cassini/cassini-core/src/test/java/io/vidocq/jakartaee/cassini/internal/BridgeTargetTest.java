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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@link ResourceMethod#implementationOf}: the method behind a bridge is the typed override among the methods of the
 * same name, and it is named only when it is the one the bridge stands for.
 */
class BridgeTargetTest {

    public interface Numbers<T extends Number> {
        @POST
        @Path("save")
        String save(T body);
    }

    /** One typed override, beside an overload of another type and one of another arity. */
    public static class Integers implements Numbers<Integer> {
        @Override
        public String save(Integer body) {
            return "integer";
        }

        public String save(String other) {
            return other;
        }

        public String save(Integer body, int extra) {
            return body + ":" + extra;
        }
    }

    /** Two methods could be the one the bridge stands for: neither is chosen. */
    public static class Ambiguous implements Numbers<Integer> {
        @Override
        public String save(Integer body) {
            return "integer";
        }

        public String save(Long other) {
            return String.valueOf(other);
        }
    }

    private static Method annotated() throws NoSuchMethodException {
        return Numbers.class.getMethod("save", Number.class);
    }

    @Test
    void theTypedOverrideBehindABridgeIsTheMethodThatImplementsTheRoute() throws Exception {
        Method implementation = ResourceMethod.implementationOf(Integers.class, annotated());

        assertEquals(Integers.class.getMethod("save", Integer.class), implementation);
        assertFalse(implementation.isBridge());
    }

    @Test
    void aBridgeWithTwoPossibleTargetsNamesNoImplementation() throws Exception {
        Method annotated = annotated();

        assertEquals(annotated, ResourceMethod.implementationOf(Ambiguous.class, annotated));
    }
}

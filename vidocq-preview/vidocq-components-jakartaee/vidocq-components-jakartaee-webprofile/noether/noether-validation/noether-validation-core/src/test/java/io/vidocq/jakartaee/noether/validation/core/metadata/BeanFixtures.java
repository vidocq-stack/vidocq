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
package io.vidocq.jakartaee.noether.validation.core.metadata;

import io.vidocq.jakartaee.noether.validation.core.metadata.ConstraintFixtures.Required;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** A small bean hierarchy: an interface, a base class, a subclass. */
public final class BeanFixtures {

    private BeanFixtures() {
        // holds static members only: never instantiated
    }

    @interface NotAConstraintEither {
    }

    public interface Named {
        @NotNull
        String getName();
    }

    @Required(message = "class level")
    @SuppressWarnings("UnusedVariable") // fixture state, read by the validator, not by Java code
    public static class Base implements Named {
        @NotNull
        private String id = "id-1";
        @Valid
        protected Object child = "child";
        public String untouched = "untouched";
        @Size(min = 1)
        public static String staticField = "ignored";

        @Override
        public String getName() {
            return "base-name";
        }

        @NotNull
        @SuppressWarnings("NullablePrimitive") // a constraint on a primitive getter, the shape under test
        public boolean isActive() {
            return true;
        }

        @NotNull
        @SuppressWarnings("NullablePrimitive") // a constraint on a primitive getter, the shape under test
        public boolean hasLabel() {
            return true;
        }

        /** Not a getter: has a parameter. */
        @NotNull
        public String getWithParameter(int ignored) {
            return "x";
        }

        /** Not a getter: void. */
        @NotNull
        @SuppressWarnings("NullableVoid") // a constraint on a void method, the shape under test
        public void getNothing() {
            // not a getter, since it returns void: the body does not matter
        }

        @NotNull
        public static String getStatic() {
            return "ignored";
        }

        /** Not a getter: wrong prefix. */
        @NotNull
        public String computeSomething() {
            return "x";
        }
    }

    @SuppressWarnings("UnusedVariable") // fixture state, read by the validator, not by Java code
    public static class Derived extends Base {
        @Size(min = 2)
        @NotAConstraintEither
        public String label = "label";

        @Required
        @Valid
        private int[] numbers = {1};
    }
}

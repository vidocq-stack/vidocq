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
package io.vidocq.jakartaee.vauban.moduleit.privatector.nested;

import jakarta.enterprise.context.Dependent;

/**
 * Beans that are private nested classes, in a package that holds nothing else the container manages: the
 * implicit constructor of a private nested class is private (vauban#694). The package is neither exported nor
 * opened.
 */
public final class NestedHolder {

    private NestedHolder() {
    }

    /** A private nested bean with the implicit constructor. */
    @Dependent
    private static class Implicit {
        @Override
        public String toString() {
            return "implicit constructor";
        }
    }

    /** A private nested bean with a private constructor of its own. */
    @Dependent
    private static class Explicit {
        private Explicit() {
        }

        @Override
        public String toString() {
            return "explicit constructor";
        }
    }

    public static Class<?> implicitType() {
        return Implicit.class;
    }

    public static Class<?> explicitType() {
        return Explicit.class;
    }
}

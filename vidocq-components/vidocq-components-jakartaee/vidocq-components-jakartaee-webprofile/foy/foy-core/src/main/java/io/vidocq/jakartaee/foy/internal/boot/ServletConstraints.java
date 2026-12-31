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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.jakartaee.foy.internal.security.ConstraintTable;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.HttpMethodConstraintElement;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.ServletSecurity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The servlets' {@code ServletSecurityElement}s on their patterns, fed into a {@link ConstraintTable.Builder}. Two
 * servlets may cover one pattern: the page engine's {@code jsp} and a disabled servlet that also lists {@code *.jsp},
 * or an application servlet on a {@code jsp-property-group} pattern the engine serves. The table would combine their
 * constraints as section 13.8.1 combines a descriptor's, where an unchecked constraint lets every request in, so the
 * weaker would win: a pattern under two different elements fails the deployment instead (BUG-20261211-23). The same
 * element twice is no conflict. A pattern a descriptor constraint targets is left to it (section 13.4.2).
 */
final class ServletConstraints {

    /** The access an {@code HttpConstraintElement} grants, compared by value. */
    private record Access(ServletSecurity.EmptyRoleSemantic semantic, ServletSecurity.TransportGuarantee transport,
                          Set<String> roles) {
        static Access of(HttpConstraintElement element) {
            return new Access(element.getEmptyRoleSemantic(), element.getTransportGuarantee(),
                    Set.copyOf(Arrays.asList(element.getRolesAllowed())));
        }
    }

    /** A {@code ServletSecurityElement} compared by value: its default access and the access of each method. */
    private record Shape(Access all, Map<String, Access> methods) {
        static Shape of(ServletSecurityElement element) {
            var methods = new HashMap<String, Access>();
            for (HttpMethodConstraintElement m : element.getHttpMethodConstraints()) {
                methods.put(m.getMethodName(), Access.of(m));
            }
            return new Shape(Access.of(element), Map.copyOf(methods));
        }
    }

    /** The servlet whose element covers a pattern first, and that element's shape. */
    private record Holder(String servlet, Shape shape) {}

    private final ConstraintTable.Builder table;
    private final Predicate<String> descriptorConstrained;
    private final Map<String, Holder> byPattern = new HashMap<>();

    ServletConstraints(ConstraintTable.Builder table, Predicate<String> descriptorConstrained) {
        this.table = table;
        this.descriptorConstrained = descriptorConstrained;
    }

    /**
     * Puts {@code element}, the constraint of the servlet {@code servlet}, on {@code patterns}.
     *
     * @throws IllegalStateException when another servlet's different element already covers one of them
     */
    void add(String servlet, Collection<String> patterns, ServletSecurityElement element) {
        Shape shape = Shape.of(element);
        List<String> added = new ArrayList<>();
        for (String pattern : patterns) {
            if (descriptorConstrained.test(pattern) || claim(pattern, servlet, shape)) added.add(pattern);
        }
        table.servlet(added, element);
    }

    /**
     * Whether {@code pattern} is new under a servlet element, now held by {@code servlet}; {@code false} when the same
     * element already covers it.
     *
     * @throws IllegalStateException when a different element covers it
     */
    private boolean claim(String pattern, String servlet, Shape shape) {
        Holder previous = byPattern.putIfAbsent(pattern, new Holder(servlet, shape));
        if (previous == null) return true;
        if (previous.shape().equals(shape)) return false;
        throw new IllegalStateException("The URL pattern " + pattern + " is under two different security"
                + " constraints, those of the servlets " + previous.servlet() + " and " + servlet
                + ": combined, the weaker would apply. Give both the same constraint, or put it in a"
                + " security-constraint of the descriptor, which wins over both");
    }
}

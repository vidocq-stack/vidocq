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
package io.vidocq.jakartaee.foy.internal.webxml;

import java.util.List;
import java.util.Optional;

/**
 * A Jakarta EE environment element of {@code web.xml} or of a web fragment, such as {@code <env-entry>} or
 * {@code <resource-ref>}. Foy reads it and does nothing with it: what binds or creates the resource it names is the
 * matching extension of the runtime.
 *
 * @param element the element, such as {@code resource-ref}
 * @param name    the name it declares, such as {@code jdbc/orders}, relative to {@code java:comp/env} unless it
 *                starts with {@code java:}; for a lifecycle callback, its class and method
 * @param children its child elements in document order, the {@code <injection-target>}s left out
 * @param injectionTargets its {@code <injection-target>}s in document order
 */
public record EnvironmentElement(String element, String name, List<Child> children,
                                 List<InjectionTarget> injectionTargets) {

    public EnvironmentElement {
        children = List.copyOf(children);
        injectionTargets = List.copyOf(injectionTargets);
    }

    /**
     * A child element.
     *
     * @param name     its name, without prefix
     * @param text     its text, empty when it has child elements; stripped, but for an {@code <env-entry-value>},
     *                 whose spaces belong to the value
     * @param children its own child elements
     */
    public record Child(String name, String text, List<Child> children) {
        public Child {
            children = List.copyOf(children);
        }
    }

    /** The field or the setter property {@code member} of {@code className}, to inject with the resource. */
    public record InjectionTarget(String className, String member) {
    }

    /** The text of the first child named {@code child}, empty when there is none. */
    public Optional<String> value(String child) {
        return children.stream().filter(c -> c.name().equals(child)).map(Child::text).findFirst();
    }
}

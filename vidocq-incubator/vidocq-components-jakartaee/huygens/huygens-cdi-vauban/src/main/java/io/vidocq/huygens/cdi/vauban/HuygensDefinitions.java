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
package io.vidocq.huygens.cdi.vauban;

import java.util.List;
import java.util.Objects;

/**
 * The managed resource definitions the deployment's classes declare, each with its
 * JNDI name (PLAN.md point 2): a naming service binds each name to the bean of its
 * definition; Huygens binds no name itself.
 *
 * <p>The build compatible extension produces one {@code @Singleton} bean of this type
 * per deployment that declares definitions, listing them sorted by name; a deployment
 * without any gets none. A consumer reads every bean of this type ({@code Instance}
 * iterates them), never a single selection.
 *
 * @param definitions the definitions, sorted by name
 */
public record HuygensDefinitions(List<Definition> definitions) {

    /**
     * A declared definition.
     *
     * @param name       the JNDI name of the definition, as the annotation gives it
     * @param kind       one of the {@code HuygensDefinitionsCreator} kind constants
     * @param qualifiers the qualifier class names of the definition; empty when the
     *                   definition is JNDI-only and its bean carries the internal
     *                   {@link HuygensBinding} qualifier instead
     */
    public record Definition(String name, String kind, List<String> qualifiers) {

        /** Checks the components. */
        public Definition {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(qualifiers, "qualifiers");
        }
    }

    /** Copies the definitions. */
    public HuygensDefinitions {
        definitions = List.copyOf(definitions);
    }
}

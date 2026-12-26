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

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@link HuygensDefinitions} bean, from the definitions
 * {@link HuygensCdiExtension} collected (PLAN.md point 2). The parameters are
 * strings only, so the freeze serializes them: the names, then the kind and the
 * comma-separated qualifier class names of each definition.
 */
public final class HuygensDefinitionsCreator implements SyntheticBeanCreator<HuygensDefinitions> {

    /** The parameters: the names, sorted, then the kind and the qualifier class names of each one. */
    public static final String NAMES = "names";
    public static final String KINDS = "kinds";
    public static final String QUALIFIERS = "qualifiers";

    /** The kinds: which managed resource a definition defines. */
    public static final String EXECUTOR = "executor";
    public static final String SCHEDULED = "scheduled";
    public static final String CONTEXT = "context";
    public static final String THREAD_FACTORY = "threadFactory";

    @Override
    public HuygensDefinitions create(Instance<Object> lookup, Parameters params) {
        String[] names = params.get(NAMES, String[].class, new String[0]);
        String[] kinds = params.get(KINDS, String[].class, new String[0]);
        String[] qualifiers = params.get(QUALIFIERS, String[].class, new String[0]);
        List<HuygensDefinitions.Definition> definitions = new ArrayList<>(names.length);
        for (int i = 0; i < names.length; i++) {
            definitions.add(new HuygensDefinitions.Definition(names[i], kinds[i], qualifierNames(qualifiers[i])));
        }
        return new HuygensDefinitions(definitions);
    }

    /** The qualifier class names of one definition, comma-separated in its parameter. */
    private static List<String> qualifierNames(String joined) {
        if (joined.isEmpty()) {
            return List.of();
        }
        return List.of(joined.split(","));
    }
}

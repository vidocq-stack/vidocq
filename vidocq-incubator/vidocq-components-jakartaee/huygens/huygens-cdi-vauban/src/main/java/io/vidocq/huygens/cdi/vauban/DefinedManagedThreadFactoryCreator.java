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

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import java.util.Set;

/**
 * Creates the {@link ManagedThreadFactory} of a {@code @ManagedThreadFactoryDefinition}
 * (H5, PLAN.md), honoring its {@code virtual} and {@code priority} attributes, passed
 * as build parameters. A named {@code context} reference is refused at build (D5).
 */
public final class DefinedManagedThreadFactoryCreator implements SyntheticBeanCreator<ManagedThreadFactory> {

    @Override
    public ManagedThreadFactory create(Instance<Object> lookup, Parameters params) {
        boolean virtual = Boolean.parseBoolean(params.get("virtual", String.class));
        int priority = Integer.parseInt(params.get("priority", String.class));
        Set<String> propagated = Set.of(params.get("propagated", String[].class));
        Set<String> cleared = Set.of(params.get("cleared", String[].class));
        Set<String> unchanged = Set.of(params.get("unchanged", String[].class));
        return Huygens.managedThreadFactory(propagated, cleared, unchanged, virtual, priority);
    }
}

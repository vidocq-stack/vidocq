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
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import java.util.Set;

/**
 * Creates the {@link ManagedExecutorService} of a {@code @ManagedExecutorDefinition}
 * (H4, PLAN.md). The definition's tuning attributes are refused at build when the
 * engine does not implement them; the engine runs on virtual threads by design
 * (H1), so the {@code virtual} attribute changes nothing. The {@code context}
 * attribute is resolved at build (PLAN.md point 2): the propagated/cleared/unchanged
 * lists of the named context definition arrive as parameters.
 */
public final class DefinedManagedExecutorServiceCreator implements SyntheticBeanCreator<ManagedExecutorService> {

    @Override
    public ManagedExecutorService create(Instance<Object> lookup, Parameters params) {
        Set<String> propagated = Set.of(params.get("propagated", String[].class));
        Set<String> cleared = Set.of(params.get("cleared", String[].class));
        Set<String> unchanged = Set.of(params.get("unchanged", String[].class));
        var tuning = new Huygens.Tuning(Integer.parseInt(params.get("maxAsync", String.class)),
                Long.parseLong(params.get("hungTaskThreshold", String.class)));
        return Huygens.managedExecutorService(propagated, cleared, unchanged, tuning);
    }
}

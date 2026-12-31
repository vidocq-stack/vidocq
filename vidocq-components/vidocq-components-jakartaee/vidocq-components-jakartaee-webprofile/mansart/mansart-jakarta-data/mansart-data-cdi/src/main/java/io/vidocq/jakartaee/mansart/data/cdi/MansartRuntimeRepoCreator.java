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
package io.vidocq.jakartaee.mansart.data.cdi;

import io.vidocq.jakartaee.mansart.data.core.MansartDataException;
import io.vidocq.jakartaee.mansart.data.core.RepositoryRuntime;
import io.vidocq.jakartaee.mansart.data.core.RuntimeRepositoryProxy;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;

/**
 * Synthetic-bean creator for {@code @Repository} interfaces discovered at runtime via the
 * {@code @Enhancement} BCE phase (M7-4) — those that have NO compile-time {@code *Impl} class
 * because {@code mansart-data-processor} did not run on their module.
 *
 * <p>The {@code itfClass} parameter holds the {@code @Repository} interface; this creator
 * resolves the shared {@link RepositoryRuntime} from the container and builds a
 * generated-class instance via {@link RuntimeRepositoryProxy#create}.
 */
public final class MansartRuntimeRepoCreator implements SyntheticBeanCreator<Object> {

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public Object create(Instance<Object> lookup, Parameters params) {
        Class<?> itfClass = params.get("itfClass", Class.class);
        if (itfClass == null) {
            throw new MansartDataException("MansartRuntimeRepoCreator: missing 'itfClass' parameter");
        }
        // M9 — same dataStore resolution as the compile-time path.
        RepositoryRuntime runtime = DataStoreResolver.resolve(lookup, itfClass);
        return RuntimeRepositoryProxy.create((Class) itfClass, runtime);
    }
}

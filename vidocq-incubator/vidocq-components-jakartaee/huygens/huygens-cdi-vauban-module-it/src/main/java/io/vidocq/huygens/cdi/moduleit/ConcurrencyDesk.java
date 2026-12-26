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
package io.vidocq.huygens.cdi.moduleit;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.concurrent.ManageableThread;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import java.util.concurrent.TimeUnit;

/** An application bean that injects the four default managed resources. */
@Dependent
public class ConcurrencyDesk {

    @Inject
    ManagedExecutorService executor;

    @Inject
    ManagedScheduledExecutorService scheduled;

    @Inject
    ContextService contextService;

    @Inject
    ManagedThreadFactory threadFactory;

    public boolean allInjected() {
        return executor != null && scheduled != null && contextService != null && threadFactory != null;
    }

    public String runTask() throws Exception {
        return executor.submit(() -> "modular").get(5, TimeUnit.SECONDS);
    }

    public String runScheduled() throws Exception {
        return scheduled.schedule(() -> "later", 10, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
    }

    /**
     * The default factory creates platform threads implementing {@link ManageableThread}
     * (D4 revised 2026-12-25: the Concurrency TCK probes {@code ManageableThread}, which
     * virtual threads do not implement — spec javadoc of {@link ManagedThreadFactory}).
     */
    public boolean createsPlatformManageableThreads() {
        Thread thread = threadFactory.newThread(() -> { });
        return !thread.isVirtual() && thread instanceof ManageableThread;
    }
}

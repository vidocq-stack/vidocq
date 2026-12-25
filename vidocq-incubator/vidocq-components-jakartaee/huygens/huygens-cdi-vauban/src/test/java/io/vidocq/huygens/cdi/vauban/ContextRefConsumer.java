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

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Injects the resources of {@link ContextRefApplication} to observe their capture. */
@ApplicationScoped
public class ContextRefConsumer {

    @Inject
    @MyQualifier
    ManagedExecutorService executor;

    @Inject
    @OtherQualifier
    ManagedScheduledExecutorService scheduled;

    @Inject
    @MyQualifier
    ManagedThreadFactory factory;

    String runOnExecutor() throws Exception {
        var seen = new AtomicReference<>("unset");
        executor.submit(() -> seen.set(DiscoveredRecordingProvider.STATE.get())).get(5, TimeUnit.SECONDS);
        return seen.get();
    }

    String runOnScheduled() throws Exception {
        var seen = new AtomicReference<>("unset");
        scheduled.schedule(() -> seen.set(DiscoveredRecordingProvider.STATE.get()), 0, TimeUnit.MILLISECONDS)
                .get(5, TimeUnit.SECONDS);
        return seen.get();
    }

    String runOnFactoryThread() throws Exception {
        var seen = new AtomicReference<>("unset");
        Thread thread = factory.newThread(() -> seen.set(DiscoveredRecordingProvider.STATE.get()));
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(5));
        return seen.get();
    }
}

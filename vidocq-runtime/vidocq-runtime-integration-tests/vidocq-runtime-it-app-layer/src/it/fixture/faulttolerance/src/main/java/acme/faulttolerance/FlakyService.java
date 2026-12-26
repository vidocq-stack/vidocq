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
package acme.faulttolerance;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.faulttolerance.Retry;

import java.util.concurrent.atomic.AtomicInteger;

/** A bean whose method always fails, retried three times: four attempts, each one a call of the interceptors after Fault Tolerance. */
@ApplicationScoped
@Counted
public class FlakyService {

    /** How often the method ran since the start. */
    static final AtomicInteger ATTEMPTS = new AtomicInteger();

    @Retry(maxRetries = 3, delay = 0, jitter = 0)
    public String fail() {
        ATTEMPTS.incrementAndGet();
        throw new IllegalStateException("always fails");
    }
}

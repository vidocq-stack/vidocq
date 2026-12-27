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
package io.vidocq.runtime.soak.driver;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * What one run does: {@code users} virtual users send requests to {@code target} for {@code duration}, each waiting
 * {@code think} between two; a sample is taken every {@code period}; the first {@code warmUp} is not judged for
 * growth. The series and the verdict go to {@code results}. With a {@code secureTarget}, two users in three reach it
 * over TLS, one over HTTP/1.1 and one over HTTP/2, trusting the certificate {@code certificate}. With
 * {@code forcedCollections} the application is asked for a full collection now and then, which measures what it keeps
 * but hides how its collector behaves on its own.
 */
public record Settings(URI target, Duration duration, Duration period, Duration warmUp, int users, Duration think,
                       Path results, URI secureTarget, Path certificate, boolean forcedCollections,
                       boolean releaseMargins) {

    /** Every user in clear text over HTTP/1.1. */
    public Settings(URI target, Duration duration, Duration period, Duration warmUp, int users, Duration think,
                    Path results) {
        this(target, duration, period, warmUp, users, think, results, null, null, true, false);
    }
}

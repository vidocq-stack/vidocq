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
package io.vidocq.huygens.examples;

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Submits a task to the default managed executor and reads its result. */
@SuppressWarnings({"java:S106", "java:S1172"}) // an example: it prints to the console, and main() has its fixed signature
public final class SubmitHello {

    private SubmitHello() {
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException, TimeoutException {
        System.out.println(submitAndGet());
    }

    static String submitAndGet() throws InterruptedException, ExecutionException, TimeoutException {
        ManagedExecutorService executor = Huygens.defaultManagedExecutorService();
        try {
            return executor.submit(() -> "hello").get(5, TimeUnit.SECONDS);
        } finally {
            // The container path, not close(): the lifecycle of a managed executor belongs
            // to the application server (spec 3.1 section 3.2), close() throws
            // IllegalStateException by design.
            Huygens.shutdownManagedExecutorService(executor);
        }
    }
}

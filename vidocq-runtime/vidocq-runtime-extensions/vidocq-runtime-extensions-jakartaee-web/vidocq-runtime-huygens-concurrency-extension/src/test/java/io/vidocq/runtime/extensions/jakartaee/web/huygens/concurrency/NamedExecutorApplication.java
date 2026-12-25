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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import io.vidocq.huygens.cdi.vauban.VaubanThreadContextProvider;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.ManagedExecutorDefinition;

/**
 * An executor definition whose {@code context} attribute names a context definition
 * that clears the CDI context type (PLAN.md point 2) — what the {@code executor}
 * attribute of {@code @Asynchronous} names in the end-to-end test.
 */
@ContextServiceDefinition(name = "java:module/concurrent/NoCdiContext",
        propagated = {ContextServiceDefinition.ALL_REMAINING},
        cleared = {VaubanThreadContextProvider.TYPE})
@ManagedExecutorDefinition(name = "java:module/concurrent/NoCdiExecutor",
        context = "java:module/concurrent/NoCdiContext")
public class NamedExecutorApplication {
}

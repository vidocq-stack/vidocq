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

import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.inject.Inject;
import java.util.concurrent.CompletableFuture;

/**
 * Two {@code @Asynchronous} methods for the end-to-end test: one on the default
 * executor, one whose {@code executor} attribute names the definition of
 * {@link NamedExecutorApplication} (PLAN.md point 2). Each reports whether the
 * request context is active on the execution thread.
 */
@ApplicationScoped
public class NamedExecutorBean {

    @Inject
    RequestProbe probe;

    @Asynchronous
    public CompletableFuture<String> onDefaultExecutor() {
        return CompletableFuture.completedFuture(requestState());
    }

    @Asynchronous(executor = "java:module/concurrent/NoCdiExecutor")
    public CompletableFuture<String> onNamedExecutor() {
        return CompletableFuture.completedFuture(requestState());
    }

    private String requestState() {
        try {
            return "active:" + probe.id();
        } catch (ContextNotActiveException _) {
            return "none";
        }
    }
}

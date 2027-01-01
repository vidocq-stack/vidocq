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
package io.vidocq.microprofile.heisenberg.internal;

import java.io.Serial;
import java.util.concurrent.CompletionStage;

/**
 * The wait for the {@link CompletionStage} of an {@code @Asynchronous} method was interrupted (by {@code @Timeout}, or
 * by the caller cancelling the future) while the stage is still running.
 *
 * <p>It is an {@link InterruptedException}, so every handler of one sees it as before. {@link BulkheadEngine} also
 * reads {@link #onCompletion(Runnable)}: the work goes on, so the permit is given back when the stage completes, not when the wait
 * ends.</p>
 */
final class PendingStageInterruptedException extends InterruptedException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient CompletionStage<?> pending;

    PendingStageInterruptedException(CompletionStage<?> pending, InterruptedException cause) {
        super(cause.getMessage());
        initCause(cause);
        this.pending = pending;
    }

    /** Runs {@code action} when the stage that was still running completes, normally or not. */
    void onCompletion(Runnable action) {
        pending.whenComplete((result, failure) -> action.run());
    }
}

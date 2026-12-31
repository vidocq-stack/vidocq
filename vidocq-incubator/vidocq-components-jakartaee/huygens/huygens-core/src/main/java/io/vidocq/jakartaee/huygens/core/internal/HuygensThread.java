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
package io.vidocq.jakartaee.huygens.core.internal;

import jakarta.enterprise.concurrent.ManageableThread;

/**
 * A platform thread created by the {@link HuygensThreadFactory} of Huygens. It
 * implements {@link ManageableThread}: {@link #isShutdown()} tells whether the
 * factory has been shut down since this thread was created. A thread born after
 * the shutdown, or shut down before it started, does not run its task: it is
 * interrupted when it starts and dies.
 * <p>
 * The task runs in the {@link ContextCapture} captured when the factory was
 * created, whatever thread called {@code newThread}.
 */
public final class HuygensThread extends Thread implements ManageableThread {

    private final HuygensThreadFactory factory;
    private final Runnable task;
    private final ContextCapture capture;
    private volatile boolean shutdown;

    HuygensThread(HuygensThreadFactory factory, ThreadGroup group, Runnable task, ContextCapture capture,
            String name, int priority) {
        super(group, name);
        this.factory = factory;
        this.task = task;
        this.capture = capture;
        setDaemon(true);
        setPriority(priority);
    }

    @Override
    public void run() {
        try {
            if (shutdown) {
                // Born shut down, or shut down before it started: the task never runs.
                interrupt();
                return;
            }
            if (capture != null) {
                capture.run(task);
            } else {
                task.run();
            }
        } finally {
            factory.threadDone(this);
        }
    }

    @Override
    public boolean isShutdown() {
        return shutdown;
    }

    /** Marks this thread as shut down; its task will not run if it has not started yet. */
    void markShutdown() {
        shutdown = true;
    }
}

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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import org.h2.api.DatabaseEventListener;
import org.h2.api.ErrorCode;

import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An H2 database event listener (URL setting {@code DATABASE_EVENT_LISTENER}) that keeps the {@code CREATE TABLE} of
 * the history table which lost the race in its statement, as a thread the scheduler does not run would: H2 calls
 * {@link #exceptionThrown} before it ends the statement, and its {@code CREATE TABLE} took the exclusive lock of the
 * {@code SYS} table before it found that the table exists, so the lock stays taken while this listener waits
 * (BUG-20261224-81). The statement goes on at the first lock timeout of another session.
 *
 * <p>H2 instantiates the listener: the state is static, {@link #reset} before each use.
 */
public final class StallingLostCreation implements DatabaseEventListener {

    private static final AtomicBoolean STALLED = new AtomicBoolean();
    private static final AtomicReference<String> FIRST_TIMED_OUT = new AtomicReference<>();
    private static volatile CountDownLatch holdsSys = new CountDownLatch(1);
    private static volatile CountDownLatch released = new CountDownLatch(1);

    /** For H2. */
    public StallingLostCreation() {
        // H2 builds it from its class name
    }

    static void reset() {
        STALLED.set(false);
        FIRST_TIMED_OUT.set(null);
        holdsSys = new CountDownLatch(1);
        released = new CountDownLatch(1);
    }

    /** Waits until the losing {@code CREATE TABLE} is stalled, with the lock of {@code SYS} taken. */
    static void awaitHoldingSys() throws InterruptedException {
        holdsSys.await();
    }

    /** The first statement H2 stopped at its lock timeout, while the losing {@code CREATE TABLE} was stalled. */
    static String firstTimedOut() {
        return FIRST_TIMED_OUT.get();
    }

    @Override
    public void exceptionThrown(SQLException e, String sql) {
        if (e.getErrorCode() == ErrorCode.LOCK_TIMEOUT_1) {
            FIRST_TIMED_OUT.compareAndSet(null, sql);
            released.countDown();
        } else if (e.getErrorCode() == ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1 && sql != null
                && sql.startsWith("CREATE TABLE " + HistoryTable.DEFAULT_NAME) && STALLED.compareAndSet(false, true)) {
            holdsSys.countDown();
            try {
                released.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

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
package io.vidocq.jakartaee.mansart.transactions.core;

import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.util.List;

/**
 * Test double that records every {@link XAResource} call made by the transaction manager.
 * Used by {@code ResourceEnlistmentTest} and {@code TwoPhaseCommitTest} to assert protocol
 * conformance.
 */
final class RecordingXAResource implements XAResource {

    final String name;
    final List<String> log;
    /** Flag flipped on prepare to simulate a rollback vote. {@code XA_OK} by default. */
    int prepareReturn = XAResource.XA_OK;
    /** When true, prepare throws XAException(XA_RBROLLBACK). */
    boolean prepareThrowsRollback;
    /** When true, commit throws XAException(XAER_RMFAIL) — used to test heuristic paths later. */
    boolean commitThrows;
    /** The error code of the {@link XAException} thrown by commit when {@link #commitThrows}. */
    int commitErrorCode = XAException.XAER_RMFAIL;
    /** The call that fails as a defective driver would, with an unchecked exception: prepare, commit or rollback. */
    String failsUnchecked = "";
    /** The branch this resource was last started with. */
    Xid startedWith;

    RecordingXAResource(String name, List<String> log) {
        this.name = name;
        this.log = log;
    }

    @Override public void start(Xid xid, int flags) { startedWith = xid; log.add(name + ".start"); }
    @Override public void end(Xid xid, int flags)   { log.add(name + ".end(" + flagName(flags) + ")"); }
    @Override public int  prepare(Xid xid) throws XAException {
        log.add(name + ".prepare");
        failUnchecked("prepare");
        if (prepareThrowsRollback) {
            throw new XAException(XAException.XA_RBROLLBACK);
        }
        return prepareReturn;
    }
    @Override public void commit(Xid xid, boolean onePhase) throws XAException {
        log.add(name + ".commit(onePhase=" + onePhase + ")");
        failUnchecked("commit");
        if (commitThrows) {
            throw new XAException(commitErrorCode);
        }
    }
    @Override public void rollback(Xid xid) {
        log.add(name + ".rollback");
        failUnchecked("rollback");
    }
    @Override public void forget(Xid xid)                 { log.add(name + ".forget"); }
    @Override public Xid[] recover(int flag)              { return new Xid[0]; }
    @Override public boolean isSameRM(XAResource other)   { return this == other; }
    @Override public int     getTransactionTimeout()      { return 0; }
    @Override public boolean setTransactionTimeout(int s) { log.add(name + ".timeout(" + s + ")"); return true; }

    private void failUnchecked(String call) {
        if (call.equals(failsUnchecked)) throw new IllegalStateException("driver failure at " + call);
    }

    private static String flagName(int f) {
        return switch (f) {
            case XAResource.TMSUCCESS  -> "TMSUCCESS";
            case XAResource.TMFAIL     -> "TMFAIL";
            case XAResource.TMSUSPEND  -> "TMSUSPEND";
            default                    -> "0x" + Integer.toHexString(f);
        };
    }
}

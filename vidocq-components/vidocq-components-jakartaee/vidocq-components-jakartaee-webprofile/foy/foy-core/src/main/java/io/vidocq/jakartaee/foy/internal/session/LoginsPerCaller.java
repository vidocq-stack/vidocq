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
package io.vidocq.jakartaee.foy.internal.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The live sessions that hold the login of each caller, oldest login first (BUG-20261214-16). A session that holds a
 * login never makes room at the live session limit; without a bound per caller, one account that logs in again and
 * again without sending the cookie back fills the limit, and every later session creation is refused. When a caller
 * holds more than {@code max} sessions, its oldest idle ones are claimed for invalidation and handed back to be ended.
 * A session in use by a request is never claimed: a caller that runs more requests at once than the bound stays above
 * it while they run, and the end of its next request applies the bound again.
 *
 * <p>A session is tracked by its object, so an id change keeps it in place. It is forgotten when it ends (expiry,
 * invalidation, eviction, close, export), on a logout, and when it logs in as another caller; a caller left without a
 * session leaves the index. A session whose invalidation was claimed is never counted again. One lock guards the
 * index: what it guards is a few map and set operations and the claims (each under its session's monitor, taken after
 * this lock, never before), and no listener runs under it.</p>
 */
final class LoginsPerCaller {

    /** The most sessions one caller holds; {@code -1}: no bound. */
    private final int max;
    private final Lock lock = new ReentrantLock();
    /** Guarded by {@link #lock}. */
    private final Map<String, SequencedSet<HttpSessionImpl>> byCaller = new HashMap<>();
    /**
     * The callers above the bound because sessions of theirs were in use: the end of their next request applies it
     * again. Written under {@link #lock}, read without it.
     */
    private final Set<String> aboveTheBound = ConcurrentHashMap.newKeySet();

    LoginsPerCaller(int max) {
        this.max = max;
    }

    /**
     * Counts {@code session} as a login of {@code caller}, the newest one. A session already counted for that caller
     * stays where it is; one counted for another caller moves; one whose invalidation was claimed is not counted.
     * Returns the oldest idle sessions of {@code caller} beyond the bound, claimed for invalidation and no longer
     * counted, for the caller of this method to end; an empty list most of the time.
     */
    List<HttpSessionImpl> loggedIn(HttpSessionImpl session, String caller) {
        // The requests of a logged-in session end here every time: they take no lock while the caller is within bound.
        if (caller.equals(session.loginCaller) && !aboveTheBound.contains(caller)) return List.of();
        lock.lock();
        try {
            String previous = session.loginCaller;
            if (!caller.equals(previous)) {
                if (previous != null) removeLocked(session, previous);
                // Written before the session's end is checked: an invalidation claimed later sees it and comes back
                // under the lock to forget it; one claimed earlier is seen here.
                session.loginCaller = caller;
                if (!session.isLive()) {
                    session.loginCaller = null;
                    return List.of();
                }
                byCaller.computeIfAbsent(caller, _ -> new LinkedHashSet<>()).add(session);
            }
            return trimLocked(caller, session);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Claims the oldest idle sessions of {@code caller} beyond the bound, other than {@code current} (the session that
     * logs in), and drops them; guarded by {@link #lock}.
     */
    private List<HttpSessionImpl> trimLocked(String caller, HttpSessionImpl current) {
        SequencedSet<HttpSessionImpl> sessions = byCaller.get(caller);
        if (max == -1 || sessions == null || sessions.size() <= max) {
            aboveTheBound.remove(caller);
            return List.of();
        }
        List<HttpSessionImpl> claimed = new ArrayList<>(sessions.size() - max);
        Iterator<HttpSessionImpl> oldest = sessions.iterator();
        while (sessions.size() > max && oldest.hasNext()) {
            HttpSessionImpl candidate = oldest.next();
            if (candidate.equals(current)) continue;
            switch (candidate.claimIfIdle()) {
                case CLAIMED -> {
                    oldest.remove();
                    candidate.loginCaller = null;
                    claimed.add(candidate);
                }
                case KEPT -> {
                    // Its end was claimed elsewhere: that end forgets it, so does this.
                    oldest.remove();
                    candidate.loginCaller = null;
                }
                case IN_USE -> {
                    // Spared: a request uses it.
                }
            }
        }
        if (sessions.size() > max) aboveTheBound.add(caller);
        else aboveTheBound.remove(caller);
        if (sessions.isEmpty()) byCaller.remove(caller);
        return claimed;
    }

    /** {@code session} no longer holds a login, or ended: it is no longer counted. */
    void ended(HttpSessionImpl session) {
        if (session.loginCaller == null) return;
        lock.lock();
        try {
            String caller = session.loginCaller;
            if (caller != null) removeLocked(session, caller);
        } finally {
            lock.unlock();
        }
    }

    private void removeLocked(HttpSessionImpl session, String caller) {
        SequencedSet<HttpSessionImpl> sessions = byCaller.get(caller);
        if (sessions != null && sessions.remove(session)) {
            if (sessions.isEmpty()) byCaller.remove(caller);
            if (sessions.size() <= max) aboveTheBound.remove(caller);
        }
        session.loginCaller = null;
    }

    /** The most sessions one caller holds; {@code -1}: no bound. */
    int max() {
        return max;
    }

    /** Test seam: the sessions counted for {@code caller}. */
    int sessionsOf(String caller) {
        lock.lock();
        try {
            SequencedSet<HttpSessionImpl> sessions = byCaller.get(caller);
            return sessions == null ? 0 : sessions.size();
        } finally {
            lock.unlock();
        }
    }

    /** Test seam: the callers the index holds an entry for. */
    int callers() {
        lock.lock();
        try {
            return byCaller.size();
        } finally {
            lock.unlock();
        }
    }
}

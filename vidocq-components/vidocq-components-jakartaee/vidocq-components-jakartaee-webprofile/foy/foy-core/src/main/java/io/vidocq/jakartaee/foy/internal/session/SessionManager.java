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

import io.vidocq.jakartaee.foy.spi.session.SessionStore;

import io.vidocq.jakartaee.foy.internal.container.ContextLoaderScope;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry;
import io.vidocq.jakartaee.foy.internal.session.SessionExport.ExportedSession;
import io.vidocq.jakartaee.foy.internal.session.SessionExport.ValueReader;
import io.vidocq.jakartaee.foy.internal.session.SessionExport.ValueTransferException;
import io.vidocq.jakartaee.foy.internal.session.SessionExport.ValueWriter;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionEvent;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Coordinates the creation, resolution, re-keying and expiration of {@link HttpSession}s of one
 * web application.
 *
 * <p>ID generation: 128 bits of {@link SecureRandom}, encoded in hex (32 chars).</p>
 * <p>Expiration (Servlet 6.1 section 7.5): a session idle beyond its maximum inactive interval,
 * and not in use by an in-flight request, is invalidated with the regular listeners
 * ({@code sessionDestroyed}, {@code valueUnbound}, {@code attributeRemoved}), either lazily when
 * a request asks for it ({@link #find}) or by the reaper ({@link #start()}), a single
 * virtual-thread scheduled task running every {@link #reaperPeriodFor min(60 s, max(1 s,
 * timeout / 2))}. {@link #close()} stops the reaper and invalidates every live session, firing
 * the same listeners. After {@code close()} no session can be created.</p>
 * <p>A swap of the application in the same JVM (a dev reload) moves the sessions instead:
 * {@link #closeExporting()} undeploys like {@code close()} but exports the live sessions, and the
 * manager of the new deployment {@linkplain #importSessions imports} them through its own class
 * loader before it serves a request. A session that moves fires {@code sessionWillPassivate} and
 * {@code sessionDidActivate} (Servlet 6.1 section 7.7.2), and no lifecycle, attribute or binding
 * event. The export is a private format of this Foy version that never leaves the process.</p>
 * <p>Live sessions are bounded by {@code maxActiveSessions} (BUG-20261206-110). At the limit, a
 * creation first ends the oldest idle session that holds no login and either holds no attribute or
 * was never joined by its client (no request sent its id back): a client that never sends the
 * cookie back, as a flood of anonymous requests, only makes room among its own sessions. Without
 * one, it ends the least recently used idle session that holds no login, attributes included.
 * Without one either, it ends the least recently used anonymous session in use by a request
 * (BUG-20261219-53): one that holds no login, is counted for no caller and is used by no
 * authenticated request. Its request keeps running and finds no session any more. Ended any way,
 * a session fires the listeners of an expiry, once. Only when every session holds a login (a
 * container login, or the mark of a request that ended authenticated) or is in use by an
 * authenticated request is the creation refused with {@link TooManySessionsException}. Imported sessions count, even above the
 * limit, and are no longer new. A session id change keeps the count.</p>
 * <p>The sessions that hold the login of one caller are bounded by {@code maxSessionsPerPrincipal}
 * (BUG-20261214-16): a request that ends authenticated counts its session for the caller's name, and when that caller
 * holds one session more than the bound, its oldest idle login session is invalidated, with the listeners of an
 * invalidation; a session in use is spared, and the end of the caller's next request applies the bound again. Without it, one account that logs in again and again without sending the cookie back fills the live
 * session limit with sessions that never make room. A login whose caller nobody named is not counted.</p>
 */
public final class SessionManager implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SessionManager.class.getName());

    public static final String COOKIE_NAME = "JSESSIONID";

    /** The import scope of a manager that was given none: it runs the import as is. */
    private static final SessionImportScope RUN_AS_IS = new SessionImportScope() {
        @Override
        public <T> T around(Supplier<T> importer) {
            return importer.get();
        }
    };

    /**
     * What {@link #importSessions} did with the sessions of an export.
     *
     * @param imported the sessions put in the store
     * @param expired the sessions idle beyond their interval at the import, the swap time included
     * @param dropped the sessions left out because a value could not be read or their id is in use
     */
    public record SessionImport(int imported, int expired, int dropped) {}

    private final SessionStore store;
    private final SecureRandom random = new SecureRandom();
    private final ServletContext servletContext;
    private final int defaultMaxInactiveSeconds;
    private ListenerRegistry listenerRegistry = new ListenerRegistry();
    /** Serialises the store re-keying of id changes with the removal of invalidated sessions. */
    private final Object renameLock = new Object();
    private ScheduledExecutorService reaper;
    private final ClassLoader applicationLoader;
    /**
     * Set by {@link #close()} or {@link #closeExporting()}: no session is created or imported
     * afterwards. Guarded by {@link #creationLock}.
     */
    private boolean closed;
    /**
     * Guards {@link #closed} and {@link #creating}. {@link #createNew()} and
     * {@link #importSessions} check {@code closed} and count themselves under it, then store their
     * sessions and fire {@code sessionCreated} or {@code sessionDidActivate} after releasing it;
     * {@link #close()} sets {@code closed} and waits until no creation is being announced. So every
     * session created before the close is in the store, fully announced, when close scans it,
     * none is created afterwards, and no listener runs under the lock (BUG-20261009-14).
     */
    private final java.util.concurrent.locks.ReentrantLock creationLock =
            new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.locks.Condition creationsAnnounced = creationLock.newCondition();
    /**
     * Creations and imports whose sessions are not stored and announced yet. Guarded by
     * {@link #creationLock}.
     */
    private int creating;
    /** Wraps every import: set by the deployment, for instance to bind its CDI container. */
    private final AtomicReference<SessionImportScope> importScope = new AtomicReference<>(RUN_AS_IS);
    /** The clock that dates an export and an import; a test seam. */
    private final AtomicReference<LongSupplier> clock = new AtomicReference<>(System::currentTimeMillis);

    /**
     * At most this many first-choice candidates in use are put back per creation: the scan goes on past the
     * candidates that can no longer make room, which it drops for good.
     */
    private static final int IN_USE_REQUEUES = 64;
    /** The least recently used sessions one scan of the store collects, to make room for that many creations. */
    private static final int LRU_BATCH = 64;
    /** How the WARNING lines about the session limit name the application. */
    private static final String WEB_APPLICATION = "The web application ";
    /** The shortest time between two WARNING lines about the session limit. */
    private static final long LIMIT_WARNING_PERIOD_MILLIS = 60_000;

    /** The most live sessions; {@code -1}: no limit. */
    private final int maxActiveSessions;
    /** Live sessions: created or imported, not yet invalidated nor departed. */
    private final AtomicInteger live = new AtomicInteger();
    /**
     * The first-choice sessions to make room at the limit, oldest first: every session created or imported while
     * there is a limit. A session that can no longer be a first choice ({@link HttpSessionImpl#mayMakeRoom()})
     * leaves it when a creation at the limit meets it, at the reaper's next scan, or at the prune that runs once
     * every {@code maxActiveSessions} creations, so that it never holds much more than the live sessions.
     */
    private final ConcurrentLinkedQueue<HttpSessionImpl> candidates = new ConcurrentLinkedQueue<>();
    /** Creations since the last prune of {@link #candidates}. */
    private final AtomicInteger creationsSincePrune = new AtomicInteger();
    /**
     * The second-choice sessions, least recently used first, as the last scan of the store found them, each with
     * the idle stamp it had then: a session used since then is skipped.
     */
    private final ConcurrentLinkedQueue<LruCandidate> leastRecentlyUsed = new ConcurrentLinkedQueue<>();
    /** Serialises the scans of the store that refill {@link #leastRecentlyUsed}. */
    private final java.util.concurrent.locks.ReentrantLock lruScan = new java.util.concurrent.locks.ReentrantLock();
    /**
     * Counts the sessions that became a second choice: announced idle, or whose access or id change ended, or that
     * logged out, while idle and holding no login. A scan of the store that found none is trusted until it moves:
     * the requests of logged-in users, and of sessions still in use, never move it.
     */
    private final AtomicLong secondChoiceEvents = new AtomicLong();
    /**
     * The value of {@link #secondChoiceEvents} when a scan of the store last found no second choice, {@code -1}
     * when the last scan found one; guarded by {@link #lruScan}. While it holds, a creation at the limit is refused
     * without scanning again: a flood while every session is in use or logged in costs no scan per request.
     */
    private long emptyScanAt = -1;
    private final AtomicLong lastEvictionWarning = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastLruWarning = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastInUseWarning = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastRefusalWarning = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastPerCallerWarning = new AtomicLong(Long.MIN_VALUE);

    /**
     * A session the last scan of the store found idle, or in use while anonymous ({@code inUse}), and the position of
     * its latest use then.
     */
    private record LruCandidate(HttpSessionImpl session, long lastUse, boolean inUse) {
        HttpSessionImpl.Eviction claim() {
            return inUse ? session.claimAnonymousInUse(lastUse) : session.claimLeastRecentlyUsed(lastUse);
        }
    }

    /** The login sessions counted per caller. */
    private final LoginsPerCaller logins;

    /** A manager with {@link RequestLimits#DEFAULT_MAX_ACTIVE_SESSIONS} live sessions at most. */
    public SessionManager(SessionStore store, ServletContext servletContext,
                          int defaultMaxInactiveSeconds) {
        this(store, servletContext, defaultMaxInactiveSeconds, RequestLimits.DEFAULT_MAX_ACTIVE_SESSIONS);
    }

    /**
     * A manager with {@link RequestLimits#DEFAULT_MAX_SESSIONS_PER_PRINCIPAL} login sessions per caller at most.
     *
     * @param maxActiveSessions the most live sessions, at least 1; {@code -1}: no limit
     * @throws IllegalArgumentException when {@code maxActiveSessions} is {@code 0} or below {@code -1}
     */
    public SessionManager(SessionStore store, ServletContext servletContext,
                          int defaultMaxInactiveSeconds, int maxActiveSessions) {
        this(store, servletContext, defaultMaxInactiveSeconds, maxActiveSessions,
                RequestLimits.DEFAULT_MAX_SESSIONS_PER_PRINCIPAL);
    }

    /**
     * @param maxActiveSessions the most live sessions, at least 1; {@code -1}: no limit
     * @param maxSessionsPerPrincipal the most sessions that hold the login of one caller, at least 1; {@code -1}: no
     *                                limit
     * @throws IllegalArgumentException when either is {@code 0} or below {@code -1}
     */
    public SessionManager(SessionStore store, ServletContext servletContext,
                          int defaultMaxInactiveSeconds, int maxActiveSessions, int maxSessionsPerPrincipal) {
        if (maxActiveSessions != -1 && maxActiveSessions < 1) {
            throw new IllegalArgumentException("maxActiveSessions must be -1 or at least 1: " + maxActiveSessions);
        }
        if (maxSessionsPerPrincipal != -1 && maxSessionsPerPrincipal < 1) {
            throw new IllegalArgumentException("maxSessionsPerPrincipal must be -1 or at least 1: "
                    + maxSessionsPerPrincipal);
        }
        this.logins = new LoginsPerCaller(maxSessionsPerPrincipal);
        this.store = store;
        this.servletContext = servletContext;
        this.defaultMaxInactiveSeconds = defaultMaxInactiveSeconds;
        this.maxActiveSessions = maxActiveSessions;
        // Built during deployment: the application's class loader, set as the context class loader
        // of the reaper while it fires listeners.
        // The deployment's loader, or none (the reaper then leaves the context loader untouched).
        this.applicationLoader = ContextLoaderScope.applicationLoaderOf(servletContext);
    }

    public void setListenerRegistry(ListenerRegistry registry) {
        this.listenerRegistry = registry;
    }

    public ListenerRegistry listenerRegistry() { return listenerRegistry; }

    /**
     * Resolves an existing session by its ID and begins an access by the calling request (the
     * request must {@linkplain HttpSessionImpl#endAccess() end} it). An expired session that no
     * request uses is invalidated, with its listeners, and reported as absent.
     */
    public HttpSessionImpl find(String id) {
        HttpSessionImpl impl = lookup(id);
        if (impl == null) return null;
        long now = System.currentTimeMillis();
        if (impl.tryAccess(now)) return impl;
        expireIfIdle(impl, now);
        return null;
    }

    /**
     * Resolves a session without beginning an access ({@code isRequestedSessionIdValid}); an
     * expired idle session is invalidated as in {@link #find}.
     */
    public HttpSessionImpl peek(String id) {
        HttpSessionImpl impl = lookup(id);
        if (impl == null) return null;
        if (expireIfIdle(impl, System.currentTimeMillis()) || impl.isGone()) return null;
        return impl;
    }

    private HttpSessionImpl lookup(String id) {
        if (id == null) return null;
        HttpSession s = store.get(id).orElse(null);
        if (!(s instanceof HttpSessionImpl impl) || impl.isGone()) return null;
        return impl;
    }

    /**
     * Creates a new session and stores it, idle.
     *
     * @throws TooManySessionsException at the live session limit, when no session can make room
     * @throws IllegalStateException once the manager is {@linkplain #close() closed} (the
     *         application is being undeployed): {@code getSession(true)} then throws it too
     */
    public HttpSessionImpl createNew() {
        return create(false, false);
    }

    /**
     * Creates a new session for the calling request, which has begun an access to it before any other thread can
     * see it (the request must {@linkplain HttpSessionImpl#endAccess() end} it): until then, it never makes room
     * for another.
     *
     * @throws TooManySessionsException at the live session limit, when no session can make room
     * @throws IllegalStateException once the manager is {@linkplain #close() closed}
     */
    public HttpSessionImpl createForRequest() {
        return create(true, false);
    }

    /**
     * {@link #createForRequest()} for a request with an authenticated caller: the session never makes room while that
     * request uses it, even before the end of the request marks its login (BUG-20261219-53).
     */
    public HttpSessionImpl createForAuthenticatedRequest() {
        return create(true, true);
    }

    private HttpSessionImpl create(boolean forRequest, boolean byCaller) {
        beginCreation();
        try {
            reservePlace();
            HttpSessionImpl s;
            try {
                s = new HttpSessionImpl(generateId(), servletContext, this, defaultMaxInactiveSeconds);
                if (forRequest) s.beginAccess(byCaller);
                store.put(s);
            } catch (RuntimeException e) {
                live.decrementAndGet();
                throw e;
            }
            announce(s, forRequest);
            s.announced();
            s.signalIfSecondChoice();
            if (maxActiveSessions != -1) {
                // Announced first: a session never makes room before its sessionCreated listeners ran.
                candidates.offer(s);
                pruneEveryLimitCreations();
            }
            return s;
        } finally {
            endCreation();
        }
    }

    /**
     * Fires {@code sessionCreated}. When a listener throws, the session no client will ever hear of is ended (its
     * access too, for a request's), with its {@code sessionDestroyed} listeners, before the failure propagates: it
     * must not keep a place of the limit, in use and so never expiring, until the restart.
     */
    private void announce(HttpSessionImpl session, boolean forRequest) {
        try {
            listenerRegistry.fireSessionCreated(session);
        } catch (RuntimeException e) {
            try {
                if (forRequest) session.endAccess();
                if (session.claimInvalidation()) session.completeInvalidation();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * Drops the first-choice candidates that can no longer make room once every {@code maxActiveSessions}
     * creations: an invalidation leaves its session in {@link #candidates}, and the queue then never holds much more
     * than the live sessions, whether the reaper runs or not.
     */
    private void pruneEveryLimitCreations() {
        if (creationsSincePrune.incrementAndGet() < maxActiveSessions) return;
        creationsSincePrune.set(0);
        candidates.removeIf(candidate -> !candidate.mayMakeRoom());
    }

    /**
     * Counts a session about to be created: below the limit at once, else after ending a session that makes room.
     *
     * @throws TooManySessionsException when no session makes room
     */
    private void reservePlace() {
        if (maxActiveSessions == -1) {
            live.incrementAndGet();
            return;
        }
        while (true) {
            int count = live.get();
            if (count < maxActiveSessions) {
                if (live.compareAndSet(count, count + 1)) return;
            } else if (!evictFirstChoice() && !evictLeastRecentlyUsed()) {
                warnAtMostEveryMinute(lastRefusalWarning, () -> WEB_APPLICATION + contextName()
                        + " has " + maxActiveSessions + " live HTTP sessions, its maxActiveSessions, and none of"
                        + " them can make room: each holds a login, or is in use by an authenticated request. New"
                        + " sessions are"
                        + " refused (503) until some end; raise the limit (vidocq.servlet.max-active-sessions,"
                        + " FoyChappeBoot.Builder.maxActiveSessions) if the application really serves that many"
                        + " clients.");
                throw new TooManySessionsException(maxActiveSessions);
            }
        }
    }

    /**
     * Ends the oldest idle first-choice session ({@link HttpSessionImpl#claimEviction()}), with the listeners of an
     * expiry. A candidate that can no longer be a first choice leaves the queue for good, and the scan goes on; one
     * in use goes back to its end, at most {@value #IN_USE_REQUEUES} times. Returns {@code false} when none was
     * claimed.
     */
    private boolean evictFirstChoice() {
        int requeued = 0;
        while (requeued < IN_USE_REQUEUES) {
            HttpSessionImpl candidate = candidates.poll();
            if (candidate == null) return false;
            switch (candidate.claimEviction()) {
                case CLAIMED -> {
                    candidate.completeInvalidation();
                    warnAtMostEveryMinute(lastEvictionWarning, () -> limitReached() + ": the oldest"
                            + " sessions that hold nothing, or that no client came back to, end to make room for"
                            + " new ones. A client that never sends its session cookie back (a crawler, a flood of"
                            + " anonymous requests) creates one at each request.");
                    return true;
                }
                case IN_USE -> {
                    candidates.offer(candidate);
                    requeued++;
                }
                case KEPT -> {
                    // It holds a login, or attributes its client joined, or it ended: no longer a first choice.
                }
            }
        }
        return false;
    }

    /**
     * Ends the least recently used idle session that holds no login, attributes included, with the listeners of an
     * expiry: the second choice, when no first choice is left. Without one, it ends the least recently used anonymous
     * session that a request uses, the last choice (BUG-20261219-53). The candidates come from a scan of the store,
     * which collects the {@value #LRU_BATCH} least recently used of each kind at once, the idle ones first; a
     * candidate used since the scan is skipped. Returns {@code false} when no session can make room this way.
     */
    private boolean evictLeastRecentlyUsed() {
        for (int scans = 0; scans < 2; scans++) {
            LruCandidate candidate;
            while ((candidate = leastRecentlyUsed.poll()) != null) {
                if (candidate.claim() == HttpSessionImpl.Eviction.CLAIMED) {
                    candidate.session().completeInvalidation();
                    warnMadeRoom(candidate.inUse());
                    return true;
                }
            }
            if (!refillLeastRecentlyUsed()) return false;
        }
        return false;
    }

    /** The WARNING line, at most once a minute, of a session that made room as the second or the last choice. */
    private void warnMadeRoom(boolean inUse) {
        if (inUse) {
            warnAtMostEveryMinute(lastInUseWarning, () -> limitReached() + ", and every session that"
                    + " holds no login is in use by a request: the least recently used anonymous sessions end to make"
                    + " room, while their requests still run (slow request bodies or responses can keep many sessions"
                    + " in use). Sessions that hold a login, or that an authenticated request uses, are kept. Raise"
                    + " the limit (vidocq.servlet.max-active-sessions) if that many clients are really expected.");
        } else {
            warnAtMostEveryMinute(lastLruWarning, () -> limitReached() + ", and every session"
                    + " that holds nothing was joined by its client: the least recently used sessions that"
                    + " hold no login end to make room, with their attributes. Raise the limit"
                    + " (vidocq.servlet.max-active-sessions) if the application really serves that many"
                    + " clients.");
        }
    }

    /** How the WARNING lines about sessions that make room begin: the application and its limit. */
    private String limitReached() {
        return WEB_APPLICATION + contextName() + " reached its limit of " + maxActiveSessions + " live HTTP sessions";
    }

    /**
     * Scans the store for the {@value #LRU_BATCH} least recently used idle sessions that hold no login, then the
     * {@value #LRU_BATCH} least recently used anonymous sessions in use, unless another creation just did, or the last
     * scan found none and no session may have become one since. Returns {@code false} when there is none.
     */
    private boolean refillLeastRecentlyUsed() {
        lruScan.lock();
        try {
            if (!leastRecentlyUsed.isEmpty()) return true;
            long events = secondChoiceEvents.get();
            if (events == emptyScanAt) return false;
            var idle = new OldestCandidates();
            var inUse = new OldestCandidates();
            for (HttpSession s : store.sessions()) {
                if (!(s instanceof HttpSessionImpl impl)) continue;
                long idleSince = impl.idleSince();
                if (idleSince >= 0) idle.offer(new LruCandidate(impl, idleSince, false));
                else inUse.offer(impl, impl.inUseSince());
            }
            List<LruCandidate> batch = idle.oldestFirst();
            batch.addAll(inUse.oldestFirst());
            if (batch.isEmpty()) {
                emptyScanAt = events;
                return false;
            }
            emptyScanAt = -1;
            leastRecentlyUsed.addAll(batch);
            return true;
        } finally {
            lruScan.unlock();
        }
    }

    /** The {@value #LRU_BATCH} least recently used candidates of one kind that a scan of the store met. */
    private static final class OldestCandidates {
        /** The newest on top, so that a full heap drops it: what stays are the least recently used. */
        private final java.util.PriorityQueue<LruCandidate> heap = new java.util.PriorityQueue<>(
                java.util.Comparator.comparingLong(LruCandidate::lastUse).reversed());

        /** Keeps {@code session}, in use since {@code lastUse}, unless that is {@code -1}: not a candidate. */
        void offer(HttpSessionImpl session, long lastUse) {
            if (lastUse >= 0) offer(new LruCandidate(session, lastUse, true));
        }

        void offer(LruCandidate candidate) {
            heap.offer(candidate);
            if (heap.size() > LRU_BATCH) heap.poll();
        }

        List<LruCandidate> oldestFirst() {
            List<LruCandidate> batch = new ArrayList<>(heap);
            batch.sort(java.util.Comparator.comparingLong(LruCandidate::lastUse));
            return batch;
        }
    }

    private static void warnAtMostEveryMinute(AtomicLong last, Supplier<String> message) {
        long now = System.currentTimeMillis();
        long previous = last.get();
        if (previous != Long.MIN_VALUE && now - previous < LIMIT_WARNING_PERIOD_MILLIS) return;
        if (last.compareAndSet(previous, now)) LOG.log(System.Logger.Level.WARNING, message);
    }

    private String contextName() {
        String path = servletContext == null ? null : servletContext.getContextPath();
        return path == null || path.isEmpty() ? "/" : path;
    }

    /** The most live sessions; {@code -1}: no limit. */
    public int maxActiveSessions() {
        return maxActiveSessions;
    }

    /** The most sessions that hold the login of one caller; {@code -1}: no limit. */
    public int maxSessionsPerPrincipal() {
        return logins.max();
    }

    /**
     * Callback from {@link HttpSessionImpl#markAuthenticated(String)}: counts {@code session} as a login of
     * {@code caller}, then ends the oldest idle sessions of that caller beyond {@code maxSessionsPerPrincipal}, each
     * claimed under the index's lock and completed through the regular invalidation ({@code sessionDestroyed}, the
     * unbinding of its attributes, the removal from the store and the count) outside every lock. A session in use is
     * never ended this way (BUG-20261214-16).
     */
    void loggedIn(HttpSessionImpl session, String caller) {
        List<HttpSessionImpl> beyond = logins.loggedIn(session, caller);
        if (beyond.isEmpty()) return;
        // Each one claimed already, under the index's lock: completed here, once.
        for (HttpSessionImpl oldest : beyond) oldest.completeInvalidation();
        warnAtMostEveryMinute(lastPerCallerWarning, () -> WEB_APPLICATION + contextName()
                + " ended the oldest session of a caller that held more than " + logins.max() + " logged-in"
                + " sessions (maxSessionsPerPrincipal, vidocq.servlet.max-sessions-per-principal): the client of that"
                + " session must log in again. A client that never sends its session cookie back logs in at each"
                + " request.");
    }

    /** Callback from a session that no longer holds a login: it is no longer counted for its caller. */
    void loginEnded(HttpSessionImpl session) {
        logins.ended(session);
    }

    /** Test seam: the live sessions counted for the login of {@code caller}. */
    int sessionsHoldingTheLoginOf(String caller) {
        return logins.sessionsOf(caller);
    }

    /** Test seam: the callers the login index holds an entry for. */
    int trackedCallers() {
        return logins.callers();
    }

    /** Test seam: the sessions tracked as candidates to make room, live or not. */
    int evictionCandidates() {
        return candidates.size();
    }

    /**
     * Counts a creation or an import that is about to store and announce sessions: the close waits
     * for it. Refused once the manager is closed.
     */
    private void beginCreation() {
        creationLock.lock();
        try {
            if (closed) throw new IllegalStateException("the web application is being undeployed");
            creating++;
        } finally {
            creationLock.unlock();
        }
    }

    /** The sessions of a creation or an import are stored and announced. */
    private void endCreation() {
        creationLock.lock();
        try {
            if (--creating == 0) creationsAnnounced.signalAll();
        } finally {
            creationLock.unlock();
        }
    }

    /** The ids of a session before and after {@link #changeSessionId}. */
    private record IdChange(String oldId, String newId) {}

    /**
     * {@code HttpServletRequest.changeSessionId} (section 7.3): gives {@code session} a fresh id,
     * re-keys it in the store (attributes, creation and access times are kept) and fires
     * {@code HttpSessionIdListener.sessionIdChanged} once. Returns the new id.
     *
     * <p>The change is claimed under the session's monitor, which every invalidation claim takes
     * too: a session whose invalidation already started is refused with
     * {@link IllegalStateException}. {@code sessionIdChanged} then fires outside every lock; an
     * invalidation claimed meanwhile is completed (with {@code sessionDestroyed}) only once the
     * listener returned, so the listener never sees a destroyed session and never blocks the
     * invalidating thread (BUG-20261009-14). The store is re-keyed under {@code renameLock}, which
     * {@link #onInvalidated} takes to remove the session, so that a dead session is never
     * re-inserted under its new id. Lock order: session monitor, then {@code renameLock}.</p>
     */
    public String changeSessionId(HttpSessionImpl session) {
        return changeSessionId(session, null);
    }

    /**
     * {@link #changeSessionId(HttpSessionImpl)}, refused with {@link IllegalStateException} unless
     * {@code session} still carries {@code expectedId} ({@code null}: any id). The check is made
     * under the session's monitor, with the change: of two requests that change the id of the
     * same session at once, the second one, which still holds the first id, is refused, so it
     * never obtains (nor sends its client) the id the first one made (BUG-20261206-106).
     */
    public String changeSessionId(HttpSessionImpl session, String expectedId) {
        IdChange change = session.underMonitor(() -> {
            if (!session.isLive()) throw new IllegalStateException("session invalidated");
            if (expectedId != null && !expectedId.equals(session.getId())) {
                throw new IllegalStateException("the session id changed on another request");
            }
            String oldId = session.getId();
            String newId;
            synchronized (renameLock) {
                do {
                    newId = generateId();
                } while (store.get(newId).isPresent());
                session.setId(newId);
                store.rename(oldId, session);
            }
            session.beginIdChange();
            return new IdChange(oldId, newId);
        });
        String oldId = change.oldId();
        String newId = change.newId();
        try {
            listenerRegistry.fireSessionIdChanged(session, oldId);
        } finally {
            session.endIdChange();
        }
        return newId;
    }

    /**
     * Callback from a session that just became a second choice to make room
     * ({@link HttpSessionImpl#signalIfSecondChoice()}).
     */
    void secondChoiceMayHaveChanged() {
        secondChoiceEvents.incrementAndGet();
    }

    /** Callback from {@link HttpSessionImpl#completeInvalidation()}. */
    void onInvalidated(HttpSessionImpl session) {
        synchronized (renameLock) {
            store.remove(session.getId());
        }
        logins.ended(session);
        live.decrementAndGet();
    }

    /** Expires {@code session} when it is idle beyond its interval and unused; reports it. */
    private boolean expireIfIdle(HttpSessionImpl session, long now) {
        if (!session.claimExpired(now)) return false;
        session.completeInvalidation();
        return true;
    }

    // ---- reaper ----

    /** The reaper period for a default timeout: {@code min(60 s, max(1 s, timeout / 2))}. */
    static Duration reaperPeriodFor(int timeoutSeconds) {
        if (timeoutSeconds <= 0) return Duration.ofSeconds(60);
        return Duration.ofSeconds(Math.clamp(timeoutSeconds / 2, 1, 60));
    }

    /** Starts the expiry reaper with the period derived from the default timeout. */
    public void start() {
        startReaper(reaperPeriodFor(defaultMaxInactiveSeconds));
    }

    /** Test seam: starts the reaper with an explicit period. */
    synchronized void startReaper(Duration period) {
        if (reaper != null) return;
        reaper = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("foy-session-reaper").factory());
        long millis = Math.max(1, period.toMillis());
        // The periodic task never completes on its own and reapSafely catches its failures: its future is not needed.
        var _ = reaper.scheduleWithFixedDelay(this::reapSafely, millis, millis, TimeUnit.MILLISECONDS);
    }

    synchronized boolean isReaperRunning() {
        return reaper != null && !reaper.isShutdown();
    }

    /**
     * Invalidates every expired, unused session of the store, then forgets the candidates to make room that can no
     * longer make it, so that they never pile up while the limit is not reached.
     */
    void reap() {
        reap(System.currentTimeMillis());
    }

    /** {@link #reap()} as of {@code now}; a test seam. */
    void reap(long now) {
        for (HttpSession s : store.sessions()) {
            if (s instanceof HttpSessionImpl impl) expireIfIdle(impl, now);
        }
        candidates.removeIf(candidate -> !candidate.mayMakeRoom());
        leastRecentlyUsed.removeIf(candidate -> candidate.session().isInvalidated());
    }

    private void reapSafely() {
        // Listeners fired by the reaper run with the application's class loader, as on a request.
        try (var _ = ContextLoaderScope.enter(applicationLoader)) {
            reap();
        } catch (RuntimeException e) {
            // A failing scan must not cancel the periodic task.
            LOG.log(System.Logger.Level.WARNING, "session expiry scan failed", e);
        }
    }

    /**
     * Undeploy: stops the reaper, then invalidates every live session with its listeners. A
     * second call is a no-op for the reaper and finds no session left.
     */
    @Override
    public void close() {
        shutDown();
        for (HttpSession s : store.sessions()) {
            if (s instanceof HttpSessionImpl impl && impl.claimInvalidation()) impl.completeInvalidation();
        }
    }

    /**
     * Refuses new creations and imports, waits for those being announced, then stops the reaper.
     * Returns {@code false} when the manager was already closed.
     */
    private boolean shutDown() {
        boolean wasOpen;
        creationLock.lock();
        try {
            wasOpen = !closed;
            closed = true;
            // Every session already stored is announced before the close ends or exports it.
            while (creating > 0) creationsAnnounced.awaitUninterruptibly();
        } finally {
            creationLock.unlock();
        }
        ScheduledExecutorService r;
        synchronized (this) {
            r = reaper;
        }
        if (r != null) {
            // Let a scan in progress finish its listeners; interrupt it only if it overruns.
            r.shutdown();
            try {
                if (!r.awaitTermination(5, TimeUnit.SECONDS)) r.shutdownNow();
            } catch (InterruptedException _) {
                r.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        return wasOpen;
    }

    // ---- moving the sessions to another deployment ----

    /**
     * Undeploy of a swap: stops creations and the reaper as {@link #close()} does, then exports the
     * live sessions instead of invalidating them. Under the application's class loader, for each
     * session of the store:
     * <ul>
     *   <li>a session idle beyond its interval is invalidated with its listeners, as today, and not
     *       exported;</li>
     *   <li>any other live session, even one still used by a request whose grace ran out, is
     *       passivated ({@code sessionWillPassivate}) and written as the passivation left it, each
     *       value on its own. If an
     *       attribute cannot be written, the session does not move: it is activated back, then
     *       invalidated with its listeners, and one WARNING line names the attribute and its class.
     *       A container note that cannot be written is left out alone (one INFO line): its user
     *       logs in again;</li>
     *   <li>a session written leaves silently: no {@code sessionDestroyed}, {@code valueUnbound} or
     *       {@code attributeRemoved}. It leaves the store, and a stale reference to it throws
     *       {@link IllegalStateException}.</li>
     * </ul>
     *
     * @return the export, for {@link #importSessions}; an export of no session when the manager was
     *         already closed, by {@code close()} or by this method
     */
    public byte[] closeExporting() {
        if (!shutDown()) return SessionExport.empty();
        List<ExportedSession> exported = new ArrayList<>();
        ValueWriter values = SessionExport.writer();
        // The listeners and the writeObject methods run with the application's class loader, as on a request.
        try (var _ = ContextLoaderScope.enter(applicationLoader)) {
            long now = clock.get().getAsLong();
            for (HttpSession s : store.sessions()) {
                if (s instanceof HttpSessionImpl impl) export(impl, now, values, exported);
            }
        }
        return SessionExport.write(exported);
    }

    /** Exports one session into {@code exported}, or ends it as the close would. */
    private void export(HttpSessionImpl session, long now, ValueWriter values, List<ExportedSession> exported) {
        if (session.claimExpired(now)) {
            session.completeInvalidation();
            return;
        }
        if (!session.claimInvalidation()) return;
        Map<String, Object> passivated = session.attributeSnapshot();
        notifyActivationListeners(session, passivated, "sessionWillPassivate",
                HttpSessionActivationListener::sessionWillPassivate);
        // A passivation listener may have flushed its state into the session: write what it left.
        Map<String, byte[]> written = new LinkedHashMap<>();
        for (Map.Entry<String, Object> attribute : session.attributeSnapshot().entrySet()) {
            try {
                written.put(attribute.getKey(), values.serialize(attribute.getValue()));
            } catch (ValueTransferException e) {
                LOG.log(System.Logger.Level.WARNING, () -> label(session.getId())
                        + " cannot move to the new deployment: its attribute " + attribute.getKey()
                        + ", of class " + e.className() + ", cannot be written (" + e.getCause()
                        + "). The session ends here.");
                notifyActivationListeners(session, passivated, "sessionDidActivate",
                        HttpSessionActivationListener::sessionDidActivate);
                session.completeInvalidation();
                return;
            }
        }
        exported.add(new ExportedSession(session.getId(), session.getCreationTime(), session.getLastAccessedTime(),
                session.idleSince(now), session.getMaxInactiveInterval(), written, writeNotes(session, values)));
        session.depart();
    }

    /** Writes the container notes of {@code session}; a note that cannot be written is left out alone. */
    private static Map<String, byte[]> writeNotes(HttpSessionImpl session, ValueWriter values) {
        Map<String, byte[]> written = new LinkedHashMap<>();
        for (Map.Entry<String, Object> note : session.noteSnapshot().entrySet()) {
            try {
                written.put(note.getKey(), values.serialize(note.getValue()));
            } catch (ValueTransferException e) {
                LOG.log(System.Logger.Level.INFO, () -> label(session.getId())
                        + " moves without its container note of class " + e.className()
                        + ", which cannot be written (" + e.getCause() + "). A login it held must be done again.");
            }
        }
        return written;
    }

    /**
     * An export of no session, as {@link #closeExporting()} returns for a manager already closed: what a deployment
     * that hands over no session gives the next one.
     */
    public static byte[] emptyExport() {
        return SessionExport.empty();
    }

    /**
     * Imports the sessions of an export written by {@link #closeExporting()}. Call it before any
     * request reaches the deployment. The import runs inside the {@linkplain #importScope import
     * scope}, with {@code loader} as the context class loader, and every value is read through
     * {@code loader}. A session idle beyond its interval, counting from the end of its last request,
     * or from the export for a session that a request still used then, is {@code expired} and
     * skipped silently; a session with an attribute that cannot be read or reads back as
     * {@code null}, or whose id is already in the store, is {@code dropped} (one WARNING line gives
     * the count and the first cause: the class and why it could not be read), and a container note
     * that cannot be read is left out alone. A class whose default {@code serialVersionUID} changed
     * (a method added) is read with its new version when its serialized form is the same.
     * An imported session keeps its id, its times, its interval, its attributes and notes, and is
     * not new; {@code sessionDidActivate} fires on its activation listeners, and no lifecycle,
     * attribute or binding event.
     *
     * @param export the bytes {@link #closeExporting()} returned
     * @param loader the application's class loader, through which every value is read
     * @return what was imported, expired and dropped
     * @throws IllegalArgumentException when {@code export} is not an export of this Foy version
     * @throws IllegalStateException once the manager is closed
     */
    public SessionImport importSessions(byte[] export, ClassLoader loader) {
        Objects.requireNonNull(export, "export");
        Objects.requireNonNull(loader, "loader");
        beginCreation();
        try {
            return importUnder(SessionExport.read(export), loader);
        } finally {
            endCreation();
        }
    }

    /**
     * Wraps every later {@linkplain #importSessions import}, the deserialization and the
     * {@code sessionDidActivate} listeners included; for instance to bind the CDI container that
     * rebinds the session's beans. Without one, the import runs as is.
     */
    public void importScope(SessionImportScope scope) {
        this.importScope.set(Objects.requireNonNull(scope, "scope"));
    }

    /** Test seam: the clock that dates the next export or import. */
    void clock(LongSupplier clock) {
        this.clock.set(clock);
    }

    private SessionImport importUnder(List<ExportedSession> sessions, ClassLoader loader) {
        try (var _ = ContextLoaderScope.enter(loader)) {
            return importScope.get().around(() -> importAll(sessions, loader));
        }
    }

    private SessionImport importAll(List<ExportedSession> sessions, ClassLoader loader) {
        long now = clock.get().getAsLong();
        var tally = new ImportTally();
        ValueReader values = SessionExport.reader(loader);
        for (ExportedSession exported : sessions) importOne(exported, values, now, tally);
        if (tally.dropped > 0) {
            LOG.log(System.Logger.Level.WARNING, () -> "Importing the HTTP sessions dropped " + tally.dropped
                    + " session(s) that could not be restored, as new ones start instead; first cause: "
                    + tally.firstCause);
        }
        return new SessionImport(tally.imported, tally.expired, tally.dropped);
    }

    private void importOne(ExportedSession exported, ValueReader values, long now, ImportTally tally) {
        if (exported.idleExpiredAt(now)) {
            tally.expired++;
            return;
        }
        if (store.get(exported.id()).isPresent()) {
            tally.drop("a session id already in use");
            return;
        }
        Map<String, Object> attributes = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> attribute : exported.attributes().entrySet()) {
            try {
                attributes.put(attribute.getKey(), values.deserialize(attribute.getValue()));
            } catch (ValueTransferException e) {
                tally.drop(dropCause(e));
                return;
            }
        }
        HttpSessionImpl session = HttpSessionImpl.imported(servletContext, this, exported, attributes,
                readNotes(exported, values));
        store.put(session);
        // Counted against the limit, even above it: an import refuses no session. As it is no longer new, it is a
        // first choice to make room only while it holds no attribute and no login; with attributes, it may still
        // make room as the least recently used.
        live.incrementAndGet();
        notifyActivationListeners(session, attributes, "sessionDidActivate",
                HttpSessionActivationListener::sessionDidActivate);
        session.announced();
        session.signalIfSecondChoice();
        if (maxActiveSessions != -1) candidates.offer(session);
        tally.imported++;
    }

    /**
     * What the drop line says of a value that could not be read: its class, or "an unreadable value" when the stream
     * failed before naming one, then the reason when there is one.
     */
    private static String dropCause(ValueTransferException e) {
        String what = e.className() == null ? "an unreadable value" : "class " + e.className();
        return e.reason() == null ? what : what + ": " + e.reason();
    }

    /** Reads the container notes of an exported session; a note that cannot be read is left out alone. */
    private static Map<String, Object> readNotes(ExportedSession exported, ValueReader values) {
        Map<String, Object> notes = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> note : exported.notes().entrySet()) {
            try {
                notes.put(note.getKey(), values.deserialize(note.getValue()));
            } catch (ValueTransferException e) {
                LOG.log(System.Logger.Level.INFO, () -> label(exported.id())
                        + " moves without a container note of class " + e.className()
                        + ", which cannot be read (" + e.getCause() + "). A login it held must be done again.");
            }
        }
        return notes;
    }

    /**
     * Fires {@code event} on each value of {@code attributes} that is an
     * {@link HttpSessionActivationListener}; a listener that fails is logged and the others still run. An
     * {@link Error} counts as a failure of the listener, except a {@link VirtualMachineError}.
     */
    private static void notifyActivationListeners(HttpSessionImpl session, Map<String, Object> attributes,
            String eventName, BiConsumer<HttpSessionActivationListener, HttpSessionEvent> event) {
        for (Object value : attributes.values()) {
            if (value instanceof HttpSessionActivationListener listener) {
                try {
                    event.accept(listener, new HttpSessionEvent(session));
                } catch (VirtualMachineError e) {
                    throw e;
                } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - deliberate: the listener's boundary
                    // A class of the old or the new layer whose initializer fails (an ExceptionInInitializerError, a
                    // LinkageError) fails this listener alone: the swap never fails on the application's code. An
                    // Error escaping here would end the undeploy halfway (the BUG-20261116-01 pattern).
                    LOG.log(System.Logger.Level.WARNING, () -> eventName + " failed on a value of class "
                            + value.getClass().getName() + " in " + label(session.getId()), e);
                }
            }
        }
    }

    /** A session as a log line names it: by the first 8 characters of its id, never the whole id. */
    private static String label(String id) {
        return "HTTP session " + HttpSessionImpl.idPrefix(id) + "...";
    }

    /** The counts of an import, and the cause of its first drop. */
    private static final class ImportTally {
        private int imported;
        private int expired;
        private int dropped;
        private String firstCause;

        void drop(String cause) {
            if (dropped == 0) firstCause = cause;
            dropped++;
        }
    }

    public SessionStore store() { return store; }

    public int defaultMaxInactiveSeconds() { return defaultMaxInactiveSeconds; }

    private String generateId() {
        byte[] buf = new byte[16];
        random.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }
}

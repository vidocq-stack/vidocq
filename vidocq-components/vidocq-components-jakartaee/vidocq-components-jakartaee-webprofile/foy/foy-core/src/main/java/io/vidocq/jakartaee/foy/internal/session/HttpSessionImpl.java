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

import io.vidocq.jakartaee.foy.internal.listener.ListenerFailures;
import io.vidocq.jakartaee.foy.spi.session.SessionMutex;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Thread-safe in-memory implementation of {@link HttpSession}.
 *
 * <p>Access times follow the {@code HttpSession} Javadoc: {@link #getLastAccessedTime()} is the
 * time of the <em>previous</em> request associated with the session. A request begins an access
 * ({@link #tryAccess}/{@link #beginAccess}) and ends it once processed ({@link #endAccess}); only
 * the end of an access moves the last-accessed time. A session in use by an in-flight request is
 * never expired, whatever its idle time.</p>
 *
 * <p>Invalidation (explicit or by expiry) fires {@code sessionDestroyed} while the session is
 * still valid, so that listeners can read its attributes, then unbinds every attribute
 * ({@code valueUnbound} and {@code attributeRemoved}) and removes the session from its store.</p>
 */
public final class HttpSessionImpl implements HttpSession, SessionMutex {

    private static final System.Logger LOG = System.getLogger(HttpSessionImpl.class.getName());

    /**
     * The note that holds the identity of a session-based login of the container (FORM, or
     * {@code HttpServletRequest.login} with it): a session holding it {@linkplain #holdsLogin() holds a login}.
     * Its value names the class that first owned it, so that an export of an earlier build reads back the same.
     */
    public static final String LOGIN_NOTE = "io.vidocq.jakartaee.foy.internal.security.FormAuthenticator.identity";

    /**
     * The note a request that ends authenticated leaves on its session ({@link #markAuthenticated()}), whatever
     * authenticated it: the container's mechanisms, or a {@code RequestAuthentication} such as Jakarta Security's.
     * A session holding it {@linkplain #holdsLogin() holds a login}; a logout removes it ({@link #forgetLogin()}).
     */
    public static final String AUTHENTICATED_NOTE = "io.vidocq.jakartaee.foy.internal.session.authenticated";

    /** What {@link #claimEviction()} and {@link #claimLeastRecentlyUsed} found. */
    enum Eviction {
        /** Claimed: the caller completes the invalidation. */
        CLAIMED,
        /** It could make room, but a request or an id change uses it now. */
        IN_USE,
        /** It does not make room this way: it holds a login, or it ended, or it is not a candidate any more. */
        KEPT
    }

    /**
     * The monitor of the session's access and invalidation state. It is a private object, never {@code this}: the
     * application receives this very session ({@code request.getSession()}), and a {@code synchronized} block of its
     * own on it, which a CDI container takes for the beans of the session scope too, must stall neither the other
     * requests of the session (access tracking) nor the reaper. Short blocks only: no I/O, no listener, no
     * application code under it.
     */
    private final Object lock = new Object();
    /**
     * What a CDI container locks to create a session-scoped bean once ({@link #mutex()}): another object than
     * {@link #lock}, so that the creation, which runs application code, never holds the container's monitor. Not an
     * attribute nor a note: it is never exported, and a session imported at a swap has one of its own.
     */
    private final Object mutex = new Object();
    private volatile String id;
    private final ServletContext servletContext;
    private final SessionManager manager;
    private final long creationTime;
    /** End of the previous access: the value of {@link #getLastAccessedTime()}. */
    private volatile long lastAccessedTime;
    /** Start or end of the most recent access: the idle time is measured from it. */
    private volatile long thisAccessedTime;
    private volatile int maxInactiveInterval;
    private volatile boolean newSession = true;
    /** Set once an invalidation started; guarded by {@link #lock}. */
    private boolean invalidating;
    private volatile boolean invalidated;
    /** Requests currently using the session; guarded by {@link #lock}. */
    private int accessCount;
    /**
     * A request with an authenticated caller uses the session ({@link #useByCaller()}): until no request uses it, it
     * never makes room while in use, even before the end of that request marks its login; guarded by {@link #lock}
     * (BUG-20261219-53).
     */
    private boolean callerInUse;
    /** Its end was claimed while a request used it, to make room for a new session (BUG-20261219-53). */
    private volatile boolean endedInUse;
    /**
     * The thread that claimed an end while a request used the session, until it completed it: only its
     * {@code sessionDestroyed} listeners may still change the attributes; guarded by {@link #lock}.
     */
    private Thread endingThread;
    /** Orders the uses of every session: the least recently used one has the smallest {@link #lastUse}. */
    private static final AtomicLong USES = new AtomicLong();
    /**
     * The position of this session's latest use (creation, begin or end of an access) in {@link #USES}: it orders
     * the sessions from the least recently used, and tells a session used since a pass over the sessions; guarded by {@link #lock}.
     */
    private long lastUse = USES.incrementAndGet();
    /**
     * Set once the manager announced the session ({@code sessionCreated}, or {@code sessionDidActivate} for an
     * import): before that, it never makes room for another.
     */
    private volatile boolean announced;
    /** {@code sessionIdChanged} notifications in progress; guarded by {@link #lock}. */
    private int idChanges;
    /** An invalidation was claimed during an id change and completes when it ends; guarded by {@link #lock}. */
    private boolean destructionDeferred;
    private final ConcurrentMap<String, Object> attributes = new ConcurrentHashMap<>();
    /**
     * Container-private values (authentication state). They are not attributes: no listener, no
     * {@code getAttributeNames}, out of the application's reach. They stay with the session object
     * across {@code changeSessionId} and are dropped on invalidation.
     */
    private final ConcurrentMap<String, Object> notes = new ConcurrentHashMap<>();
    /**
     * The caller whose login this session is counted for at {@link LoginsPerCaller}, {@code null} when it is counted
     * for none; written under that index's lock (BUG-20261214-16).
     */
    volatile String loginCaller;

    /** The object a CDI container locks to create the session's beans once; the same for the life of the session. */
    @Override public Object mutex() { return mutex; }

    public Object note(String key) { return notes.get(key); }
    public void setNote(String key, Object value) { notes.put(key, value); }
    /**
     * Removes a note. Removing a login note stops counting the session at the session limits once it holds no login
     * any more, but is no logout: no {@code SessionWatch} hears it, and the other login note may remain. A logout,
     * which the watches hear, is {@link #forgetLogin()}.
     */
    public Object removeNote(String key) {
        Object removed = notes.remove(key);
        if (removed != null && (LOGIN_NOTE.equals(key) || AUTHENTICATED_NOTE.equals(key))) {
            if (!holdsLogin()) loginEnded();
            signalIfSecondChoice();
        }
        return removed;
    }

    public HttpSessionImpl(String id, ServletContext ctx, SessionManager manager, int maxInactiveSeconds) {
        this(id, ctx, manager, maxInactiveSeconds, System.currentTimeMillis());
    }

    private HttpSessionImpl(String id, ServletContext ctx, SessionManager manager, int maxInactiveSeconds,
                            long creationTime) {
        this.id = id;
        this.servletContext = ctx;
        this.manager = manager;
        this.creationTime = creationTime;
        this.lastAccessedTime = creationTime;
        this.thisAccessedTime = creationTime;
        this.maxInactiveInterval = maxInactiveSeconds;
    }

    /**
     * A session imported from another deployment ({@link SessionManager#importSessions}): its id, times, interval,
     * attributes and notes as they were exported, and no longer new. {@link #getLastAccessedTime()} is the end of the
     * last request that completed before the export; the idle time counts from {@link #idleSince(long)} at the export.
     * No listener fires.
     */
    static HttpSessionImpl imported(ServletContext ctx, SessionManager manager, SessionExport.ExportedSession exported,
                                    Map<String, Object> attributes, Map<String, Object> notes) {
        var session = new HttpSessionImpl(exported.id(), ctx, manager, exported.maxInactiveInterval(),
                exported.creationTime());
        session.lastAccessedTime = exported.lastAccessedTime();
        session.thisAccessedTime = exported.idleSince();
        session.newSession = false;
        session.attributes.putAll(attributes);
        session.notes.putAll(notes);
        return session;
    }

    /** The first 8 characters of a session id: a whole id is a credential, never logged. */
    static String idPrefix(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    // ---- access tracking ----

    /**
     * Begins an access by a request that found the session by its id. Returns {@code false},
     * leaving the session untouched, when it is invalidated or has expired while unused.
     */
    boolean tryAccess(long now) {
        synchronized (lock) {
            if (invalidating || invalidated) return false;
            if (accessCount == 0 && isIdleExpired(now)) return false;
            accessCount++;
            lastUse = USES.incrementAndGet();
            thisAccessedTime = now;
            newSession = false;
            return true;
        }
    }

    /** Begins an access by the request that created the session, a request without an authenticated caller. */
    public void beginAccess() {
        beginAccess(false);
    }

    /**
     * Begins an access by the request that created the session.
     *
     * @param byCaller the request has an authenticated caller: the session never makes room while it runs
     */
    void beginAccess(boolean byCaller) {
        synchronized (lock) {
            accessCount++;
            if (byCaller) callerInUse = true;
            lastUse = USES.incrementAndGet();
            thisAccessedTime = System.currentTimeMillis();
        }
    }

    /**
     * A request with an authenticated caller uses the session: until no request uses it any more, it is not anonymous
     * and never makes room while in use (BUG-20261219-53). Returns {@code false}, changing nothing, when its end was
     * claimed already: the request then finds no session ({@link #isGone()}).
     */
    public boolean useByCaller() {
        synchronized (lock) {
            if (invalidating || invalidated) return false;
            callerInUse = true;
            return true;
        }
    }

    /**
     * Ends an access: the end of this request becomes the session's last-accessed time. The
     * {@code isNew} flag is left alone: only a request that finds the session by the id the
     * client sent ({@link #tryAccess}) shows that the client joined it.
     */
    public void endAccess() {
        synchronized (lock) {
            if (accessCount > 0) accessCount--;
            if (accessCount == 0) callerInUse = false;
            lastUse = USES.incrementAndGet();
            long now = System.currentTimeMillis();
            thisAccessedTime = now;
            lastAccessedTime = now;
            if (accessCount == 0 && isSecondChoice()) signalSecondChoice();
        }
    }

    /**
     * Whether the session may make room as the least recently used one now: announced, idle, not ending, holding
     * no login. Guarded by {@link #lock}.
     */
    private boolean isSecondChoice() {
        return announced && !invalidating && !invalidated && accessCount == 0 && idChanges == 0 && !holdsLogin();
    }

    /**
     * Whether the session may make room while a request uses it, as an anonymous one (BUG-20261219-53): announced, in
     * use, not ending, no id change running, holding no login, counted for no caller, and used by no authenticated
     * request. Guarded by {@link #lock}.
     */
    private boolean isAnonymousInUse() {
        return announced && !invalidating && !invalidated && accessCount > 0 && idChanges == 0 && !callerInUse
                && loginCaller == null && !holdsLogin();
    }

    /**
     * Tells the manager that this session may make room, idle as the least recently used one or in use as an
     * anonymous one, when it may: a scan of the sessions that found none is then worth running again. A session
     * holding a login, or used by an authenticated request, never wakes it, so the requests of logged-in users cost
     * the refused creations no scan (BUG-20261206-110).
     */
    void signalIfSecondChoice() {
        boolean candidate;
        synchronized (lock) {
            candidate = isSecondChoice() || isAnonymousInUse();
        }
        if (candidate) signalSecondChoice();
    }

    /** The session no longer holds a login: it is no longer counted for its caller. */
    private void loginEnded() {
        if (manager != null) manager.loginEnded(this);
    }

    private void signalSecondChoice() {
        if (manager != null) manager.secondChoiceMayHaveChanged();
    }

    /**
     * The reference of the idle time for an export at {@code now}: the end of the last request that completed, or
     * {@code now} while a request still uses the session. A session in use never expires on this side, however
     * long the request runs (a server-sent event stream), so its idle time starts with the export.
     */
    long idleSince(long now) {
        synchronized (lock) {
            return accessCount > 0 ? now : Math.max(lastAccessedTime, thisAccessedTime);
        }
    }

    /** {@code true} when the session is idle beyond its maximum inactive interval. */
    private boolean isIdleExpired(long now) {
        return idleBeyond(maxInactiveInterval, thisAccessedTime, now);
    }

    /** {@code true} when a session idle since {@code since} is beyond {@code maxInactiveSeconds} at {@code now}. */
    static boolean idleBeyond(int maxInactiveSeconds, long since, long now) {
        return maxInactiveSeconds > 0 && now - since >= maxInactiveSeconds * 1000L;
    }

    /**
     * Claims the session for expiry: succeeds only when no request uses it, it has been idle
     * beyond its maximum inactive interval and no invalidation started. The caller then
     * {@linkplain #completeInvalidation() completes} the invalidation.
     */
    boolean claimExpired(long now) {
        synchronized (lock) {
            if (invalidating || invalidated || accessCount > 0 || !isIdleExpired(now)) return false;
            invalidating = true;
            return true;
        }
    }

    /**
     * Whether the session holds a login: the identity of a container login ({@link #LOGIN_NOTE}), or the mark of a
     * request that ended authenticated ({@link #AUTHENTICATED_NOTE}). Such a session never makes room for another
     * at the live session limit (BUG-20261206-110).
     */
    boolean holdsLogin() {
        return notes.containsKey(LOGIN_NOTE) || notes.containsKey(AUTHENTICATED_NOTE);
    }

    /**
     * A request that used this session ended authenticated: the session now {@linkplain #holdsLogin() holds a
     * login}.
     */
    public void markAuthenticated() {
        if (!invalidated) notes.put(AUTHENTICATED_NOTE, true);
    }

    /**
     * {@link #markAuthenticated()}, and counts the session as a login of {@code caller}: when that caller then holds
     * more sessions than the manager's {@code maxSessionsPerPrincipal}, its oldest ones end (BUG-20261214-16).
     *
     * A session whose invalidation was claimed is left alone: it is never counted again (BUG-20261214-16).
     *
     * @param caller the name of the caller whose login the session holds; {@code null}: unknown, counted for none
     */
    public void markAuthenticated(String caller) {
        if (!isLive()) return;
        notes.put(AUTHENTICATED_NOTE, true);
        if (caller != null && manager != null) manager.loggedIn(this, caller);
    }

    /**
     * A logout: the session no longer holds a login of the container nor the mark of an authenticated request. The
     * container's {@code SessionWatch}es hear it last (the WebSocket container closes the WebSockets this session
     * authenticated), their failures propagating to the caller of {@code logout()}.
     */
    public void forgetLogin() {
        notes.remove(LOGIN_NOTE);
        notes.remove(AUTHENTICATED_NOTE);
        loginEnded();
        signalIfSecondChoice();
        if (manager != null) manager.listenerRegistry().fireLoggedOut(this);
    }

    /**
     * Claims the session to make room for a new one at the live session limit, first choice (BUG-20261206-110): an
     * idle session that holds no {@linkplain #holdsLogin() login} and either holds no attribute or was never joined
     * by its client (no request sent its id back). Losing it costs no client a state it came back to. Claimed, the
     * caller {@linkplain #completeInvalidation() completes} the invalidation, with the listeners of an expiry.
     */
    Eviction claimEviction() {
        synchronized (lock) {
            if (!isFirstChoice()) return Eviction.KEPT;
            if (accessCount > 0 || idChanges > 0) return Eviction.IN_USE;
            invalidating = true;
            return Eviction.CLAIMED;
        }
    }

    /**
     * {@code false} when {@link #claimEviction()} would keep this session: it ended, holds a login, or its client
     * joined it while it holds attributes. The manager then stops tracking it as a first choice for good, even if
     * it empties later; it may still make room as the least recently used session ({@link #claimLeastRecentlyUsed}).
     */
    boolean mayMakeRoom() {
        synchronized (lock) {
            return isFirstChoice();
        }
    }

    private boolean isFirstChoice() {
        return !invalidating && !invalidated && !holdsLogin() && (newSession || attributes.isEmpty());
    }

    /** The manager announced the session: from now on it may make room for another. */
    void announced() {
        announced = true;
    }

    /**
     * When the session may make room as the least recently used one (announced, idle, not ending, holding no
     * login), the position of its latest use ({@link #lastUse}); {@code -1} otherwise.
     */
    long idleSince() {
        synchronized (lock) {
            return isSecondChoice() ? lastUse : -1;
        }
    }

    /**
     * Claims the session to make room as the least recently used one, second choice (BUG-20261206-110): it holds no
     * login, no request uses it, and no request used it since {@link #idleSince()} answered {@code seen}. Its
     * attributes are lost: the price of serving a new client when every session that holds nothing is gone.
     */
    Eviction claimLeastRecentlyUsed(long seen) {
        synchronized (lock) {
            if (invalidating || invalidated || holdsLogin() || lastUse != seen) return Eviction.KEPT;
            if (accessCount > 0 || idChanges > 0) return Eviction.KEPT;
            invalidating = true;
            return Eviction.CLAIMED;
        }
    }

    /**
     * When the session may make room while a request uses it, as an anonymous one, the position of its latest use
     * ({@link #lastUse}, the start of its latest access); {@code -1} otherwise (BUG-20261219-53).
     */
    long inUseSince() {
        synchronized (lock) {
            return isAnonymousInUse() ? lastUse : -1;
        }
    }

    /**
     * Claims the session to make room while a request uses it, last choice (BUG-20261219-53): it is anonymous (no
     * login, counted for no caller, used by no authenticated request), and no request began or ended an access since
     * {@link #inUseSince()} answered {@code seen}. The request that uses it keeps running: from now on it finds no
     * session ({@link #isGone()}), and the caller {@linkplain #completeInvalidation() completes} the invalidation.
     */
    Eviction claimAnonymousInUse(long seen) {
        synchronized (lock) {
            if (lastUse != seen || !isAnonymousInUse()) return Eviction.KEPT;
            invalidating = true;
            endedInUse = true;
            endingThread = Thread.currentThread();
            return Eviction.CLAIMED;
        }
    }

    /**
     * Claims the session to keep its caller within {@code maxSessionsPerPrincipal} (BUG-20261214-16): only while no
     * request and no id change uses it, so that the bound never ends a session under a request. {@code KEPT}: it
     * ended, or its end was claimed already.
     */
    Eviction claimIfIdle() {
        synchronized (lock) {
            if (invalidating || invalidated) return Eviction.KEPT;
            if (accessCount > 0 || idChanges > 0) return Eviction.IN_USE;
            invalidating = true;
            return Eviction.CLAIMED;
        }
    }

    /** Claims the session for an invalidation that does not depend on idleness (undeploy). */
    boolean claimInvalidation() {
        synchronized (lock) {
            if (invalidating || invalidated) return false;
            invalidating = true;
            return true;
        }
    }

    /**
     * Second half of an invalidation claimed by {@link #claimExpired}, {@link #claimInvalidation}
     * or {@link #invalidate()}: {@code sessionDestroyed}, then the unbinding of the attributes,
     * then the removal from the store. A failing listener is logged and does not stop the
     * invalidation.
     */
    void completeInvalidation() {
        synchronized (lock) {
            // An id-change listener is running: it must not see a destroyed session, and the
            // invalidating thread must not wait for it. The id change completes the invalidation.
            if (idChanges > 0) {
                destructionDeferred = true;
                return;
            }
        }
        try {
            manager.listenerRegistry().fireSessionDestroyed(this);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "sessionDestroyed failed for session " + idPrefix(id) + "...", e);
        }
        invalidated = true;
        notes.clear();
        for (String name : new ArrayList<>(attributes.keySet())) {
            Object v = attributes.remove(name);
            if (v == null) continue;
            var failures = new ListenerFailures();
            if (v instanceof HttpSessionBindingListener l) {
                failures.call(() -> l.valueUnbound(new HttpSessionBindingEvent(this, name, v)));
            }
            failures.call(() -> manager.listenerRegistry().fireSessionAttributeRemoved(this, name, v));
            RuntimeException failure = failures.first();
            if (failure != null) {
                LOG.log(System.Logger.Level.WARNING,
                        "unbinding " + name + " failed for session " + idPrefix(id) + "...", failure);
            }
        }
        manager.onInvalidated(this);
        synchronized (lock) {
            endingThread = null;
        }
    }

    /**
     * Second half of an export claimed by {@link #claimInvalidation}: the session moved to another deployment, so it
     * leaves without ending. It is marked invalidated, so that a stale reference throws
     * {@link IllegalStateException}, its attributes and notes are cleared without any event, and it leaves the
     * store. No {@code sessionDestroyed}, {@code valueUnbound} or {@code attributeRemoved} fires.
     */
    void depart() {
        invalidated = true;
        attributes.clear();
        notes.clear();
        manager.onInvalidated(this);
    }

    /** A copy of the attributes, for an export. */
    Map<String, Object> attributeSnapshot() {
        return new LinkedHashMap<>(attributes);
    }

    /** A copy of the container notes, for an export. */
    Map<String, Object> noteSnapshot() {
        return new LinkedHashMap<>(notes);
    }

    /**
     * {@code true} while no invalidation started. {@link SessionManager#changeSessionId} checks it
     * while holding this session's monitor, which every invalidation claim also takes, so that an
     * id change and an invalidation never interleave.
     */
    boolean isLive() {
        synchronized (lock) {
            return !invalidating && !invalidated;
        }
    }

    /** An id change claimed under this session's monitor is about to notify its listeners. */
    void beginIdChange() {
        synchronized (lock) {
            idChanges++;
        }
    }

    /** The id-change listeners returned: completes an invalidation claimed meanwhile, if any. */
    void endIdChange() {
        boolean complete;
        synchronized (lock) {
            idChanges--;
            complete = idChanges == 0 && destructionDeferred;
            if (complete) destructionDeferred = false;
        }
        if (complete) completeInvalidation();
        else signalIfSecondChoice();
    }

    /**
     * Runs {@code action} under this session's monitor, the one every claim and every access takes: the monitor is
     * private to the session and never reaches the application, so a block run here is the only way for the manager to
     * make several steps atomic with them. The monitor is reentrant.
     */
    <T> T underMonitor(Supplier<T> action) {
        synchronized (lock) {
            return action.get();
        }
    }

    /** Re-keys the session ({@link SessionManager#changeSessionId}, under this session's monitor). */
    void setId(String newId) { this.id = newId; }

    // ---- HttpSession ----

    @Override public long getCreationTime() { checkValid(); return creationTime; }
    @Override public String getId() { return id; }
    @Override public long getLastAccessedTime() { checkValid(); return lastAccessedTime; }
    @Override public ServletContext getServletContext() { return servletContext; }
    @Override public void setMaxInactiveInterval(int interval) { this.maxInactiveInterval = interval; }
    @Override public int getMaxInactiveInterval() { return maxInactiveInterval; }

    @Override public Object getAttribute(String name) { checkValid(); return attributes.get(name); }
    @Override public Enumeration<String> getAttributeNames() {
        checkValid();
        return Collections.enumeration(new ArrayList<>(attributes.keySet()));
    }
    @Override public void setAttribute(String name, Object value) {
        checkValid();
        if (value == null) { removeAttribute(name); return; }
        Object previous;
        synchronized (lock) {
            checkWritable();
            previous = attributes.put(name, value);
        }
        // HttpSessionBindingListener (spec Servlet 6.1 §7.7.3). Each listener is told whatever the ones before it
        // threw; the first failure is rethrown once all were told.
        var failures = new ListenerFailures();
        if (value instanceof HttpSessionBindingListener l) {
            failures.call(() -> l.valueBound(new HttpSessionBindingEvent(this, name, value)));
        }
        if (previous instanceof HttpSessionBindingListener l) {
            failures.call(() -> l.valueUnbound(new HttpSessionBindingEvent(this, name, previous)));
        }
        if (previous == null) {
            failures.call(() -> manager.listenerRegistry().fireSessionAttributeAdded(this, name, value));
        } else {
            failures.call(() -> manager.listenerRegistry().fireSessionAttributeReplaced(this, name, previous));
        }
        failures.rethrow();
    }
    @Override public void removeAttribute(String name) {
        checkValid();
        Object previous;
        synchronized (lock) {
            checkWritable();
            previous = attributes.remove(name);
        }
        if (previous == null) return;
        var failures = new ListenerFailures();
        if (previous instanceof HttpSessionBindingListener l) {
            failures.call(() -> l.valueUnbound(new HttpSessionBindingEvent(this, name, previous)));
        }
        failures.call(() -> manager.listenerRegistry().fireSessionAttributeRemoved(this, name, previous));
        failures.rethrow();
    }

    @Override public void invalidate() {
        checkValid();
        if (!claimInvalidation()) throw new IllegalStateException("session already invalidated");
        completeInvalidation();
    }

    @Override public boolean isNew() { checkValid(); return newSession; }

    public boolean isInvalidated() { return invalidated; }

    /**
     * {@code true} once the session is {@linkplain #isInvalidated() invalidated}, or once its end was claimed to make
     * room while a request used it ({@link #claimAnonymousInUse}): the request that used it then finds no session any
     * more, even while the {@code sessionDestroyed} listeners of the end still run on the thread that claimed it.
     */
    public boolean isGone() { return invalidated || endedInUse; }

    private void checkValid() {
        if (invalidated) throw new IllegalStateException("session invalidated");
    }

    /**
     * Refuses a change of the attributes once an end was claimed while a request used the session, from any thread
     * but the one that ends it (its {@code sessionDestroyed} listeners): a value set after the unbinding started would
     * never be unbound (BUG-20261219-53). Called under {@link #lock}, which the claim takes too, around the change.
     */
    private void checkWritable() {
        checkValid();
        if (endedInUse &&!Thread.currentThread().equals(endingThread)) {
            throw new IllegalStateException("session invalidated");
        }
    }
}

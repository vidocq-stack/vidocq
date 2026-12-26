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
package io.vidocq.vauban.core.context;

import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.Destroyed;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The request context. Its state is bound to a scope ({@link #runInScope}, a {@link ScopedValue}),
 * or, when activated imperatively ({@link #activate} / {@link #deactivate}, as the built-in
 * {@code RequestContextController} does for a servlet listener), to the current thread: two
 * threads activating it each have their own request (Vidocq/vauban#147).
 *
 * <p>Activation fires {@code @Initialized(RequestScoped.class)}; deactivation fires
 * {@code @BeforeDestroyed}, destroys the instances, then fires {@code @Destroyed}
 * (CDI 4.1 §6.7.1).</p>
 */
public final class RequestContext implements AlterableContext {

    record ContextualInstance(Object instance, CreationalContext<?> ctx) {}

    static final class RequestContextState {
        /**
         * Guards {@link #instances}. Reentrant: creating a bean can resolve another bean of the
         * same scope on the same thread. Threads sharing the request wait for one another, so a
         * bean is created once.
         */
        final ReentrantLock lock = new ReentrantLock();
        final Map<Contextual<?>, ContextualInstance> instances = new HashMap<>();
        volatile boolean active = false;
    }

    private static final System.Logger LOG = System.getLogger(RequestContext.class.getName());

    /** How many times deactivation destroys what the previous round of {@code @PreDestroy} created. */
    static final int DESTRUCTION_ROUNDS = 8;

    private static final ScopedValue<RequestContextState> STATE = ScopedValue.newInstance();

    /** The state of an imperative activation, per thread. Removed on deactivation. */
    @SuppressWarnings("ThreadLocalUsage") // one per container: each container keeps its own activations
    private final ThreadLocal<RequestContextState> threadState = new ThreadLocal<>();

    /** Fires a context event with the given qualifier; set by the container, {@code null} until then. */
    private volatile Consumer<Annotation> lifecycleEvents;

    /** Gives the context the way to fire its {@code @Initialized} / {@code @BeforeDestroyed} / {@code @Destroyed} events. */
    public void lifecycleEvents(Consumer<Annotation> events) {
        this.lifecycleEvents = events;
    }

    /** Fires a context event, once the container gave the way to. */
    private void fire(Annotation qualifier) {
        var events = lifecycleEvents;
        if (events != null) {
            events.accept(qualifier);
        }
    }

    /** The current state, or {@code null} when neither a scope nor this thread activated the context. */
    private RequestContextState currentState() {
        return STATE.isBound() ? STATE.get() : threadState.get();
    }

    private RequestContextState activeState() {
        var state = currentState();
        if (state == null || !state.active) {
            throw new ContextNotActiveException("RequestScope is not active");
        }
        return state;
    }

    @Override
    public Class<? extends Annotation> getScope() {
        return RequestScoped.class;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Contextual<T> contextual, CreationalContext<T> creationalContext) {
        var state = activeState();
        state.lock.lock();
        try {
            var ci = state.instances.get(contextual);
            if (ci != null) {
                return (T) ci.instance();
            }
            if (creationalContext == null) {
                return null;
            }
            var instance = contextual.create(creationalContext);
            state.instances.put(contextual, new ContextualInstance(instance, creationalContext));
            return instance;
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Contextual<T> contextual) {
        var state = activeState();
        state.lock.lock();
        try {
            var ci = state.instances.get(contextual);
            return ci != null ? (T) ci.instance() : null;
        } finally {
            state.lock.unlock();
        }
    }

    @Override
    public boolean isActive() {
        var state = currentState();
        return state != null && state.active;
    }

    @Override
    public void destroy(Contextual<?> contextual) {
        var state = currentState();
        if (state != null) {
            destroy(state, contextual);
        }
    }

    @SuppressWarnings("unchecked")
    private static void destroy(RequestContextState state, Contextual<?> contextual) {
        ContextualInstance ci;
        state.lock.lock();
        try {
            ci = state.instances.remove(contextual);
        } finally {
            state.lock.unlock();
        }
        if (ci != null) {
            ((Contextual<Object>) contextual).destroy(ci.instance(), (CreationalContext<Object>) ci.ctx());
            ci.ctx().release();
        }
    }

    /** Activates the context for the current scope, or else for the current thread. */
    public void activate() {
        RequestContextState state;
        if (STATE.isBound()) {
            state = STATE.get();
        } else {
            state = threadState.get();
            if (state == null) {
                state = new RequestContextState();
                threadState.set(state);
            }
        }
        state.lock.lock();
        try {
            state.active = true;
            state.instances.clear();
        } finally {
            state.lock.unlock();
        }
        fire(Initialized.Literal.REQUEST);
    }

    /** Destroys the instances of a request, then those their destruction created, round after round. */
    private static void destroyAll(RequestContextState state) {
        for (int round = 0; round < DESTRUCTION_ROUNDS; round++) {
            var contextuals = instancesOf(state);
            if (contextuals.isEmpty()) {
                return;
            }
            for (var contextual : contextuals) {
                destroy(state, contextual);
            }
        }
        var left = instancesOf(state);
        if (!left.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING,
                    "The request context ends with {0} instance(s) still created by the @PreDestroy of others"
                            + " after {1} rounds of destruction; they are discarded without their @PreDestroy: {2}",
                    left.size(), DESTRUCTION_ROUNDS, left);
        }
    }

    private static List<Contextual<?>> instancesOf(RequestContextState state) {
        state.lock.lock();
        try {
            return new ArrayList<>(state.instances.keySet());
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Destroys the instances of the current request and deactivates the context. A {@code @PreDestroy}
     * may use a request bean that has no instance yet, or one destroyed before it: that instance is
     * created while the request ends, and destroyed with it too (CDI 4.1 §6.3, Vidocq/vidocq#919). Two
     * beans that create each other in their {@code @PreDestroy} would never let the request end: after
     * {@value #DESTRUCTION_ROUNDS} rounds, what is left is discarded with a warning.
     */
    public void deactivate() {
        var state = currentState();
        if (state == null) {
            return;
        }
        try {
            if (state.active) {
                fire(BeforeDestroyed.Literal.REQUEST);
            }
            destroyAll(state);
        } finally {
            boolean wasActive = state.active;
            state.lock.lock();
            try {
                state.instances.clear();
                state.active = false;
            } finally {
                state.lock.unlock();
            }
            if (!STATE.isBound()) {
                threadState.remove();
            }
            if (wasActive) {
                fire(Destroyed.Literal.REQUEST);
            }
        }
    }

    /**
     * Wraps an action so that it runs bound to the request of the calling thread, whichever thread
     * runs it: the way a thread that is not a subtask of a {@code StructuredTaskScope} joins the
     * request (the subtasks inherit it on their own).
     */
    Runnable inCurrentRequest(Runnable action) {
        var state = activeState();
        return () -> ScopedValue.where(STATE, state).run(action);
    }

    /**
     * A request state captured on one thread, bindable on another. Opaque outside this
     * class: only {@link #captureRequest()} creates one and only {@link #bindRequest(CapturedRequest)}
     * consumes it.
     */
    public static final class CapturedRequest {
        private final RequestContextState state;

        private CapturedRequest(RequestContextState state) {
            this.state = state;
        }
    }

    /**
     * Captures the request active on the current thread — whether activated imperatively
     * ({@link #activate()}) or bound to a scope ({@link #runInScope}) — or returns
     * {@code null} when no request is active on it. The capture shares the instances with
     * the capturing thread: binding it on another thread makes that thread see the very
     * same request, which is the primitive cross-thread context propagation adapters
     * need (Jakarta Concurrency {@code ThreadContextProvider}, huygens-cdi-vauban).
     *
     * <p>The captured request lives as long as the capturing thread's request does:
     * deactivating it there — or calling {@link #deactivate()} on a thread bound to the
     * capture — destroys the instances under every thread still bound to it.</p>
     */
    public CapturedRequest captureRequest() {
        var state = currentState();
        return state != null && state.active ? new CapturedRequest(state) : null;
    }

    /**
     * Binds a captured request to the current thread, replacing any imperative activation
     * it had, and returns the previously bound capture — or {@code null} — so the caller
     * can restore it with another call. Binding {@code null} clears the thread's request.
     *
     * <p>The binding is imperative (per thread): a thread running inside
     * {@link #runInScope} keeps its scope-bound request, which shadows this binding.</p>
     */
    public CapturedRequest bindRequest(CapturedRequest captured) {
        var previousState = threadState.get();
        var previous = previousState != null ? new CapturedRequest(previousState) : null;
        if (captured == null) {
            threadState.remove();
        } else {
            threadState.set(captured.state);
        }
        return previous;
    }

    public void runInScope(Runnable action) {
        ScopedValue.where(STATE, new RequestContextState()).run(() -> {
            activate();
            try {
                action.run();
            } finally {
                deactivate();
            }
        });
    }
}

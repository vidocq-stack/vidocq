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
package io.vidocq.jakartaee.vauban.core.context;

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

    /** The binding frame of the current thread, installed by {@link #bind}. A {@code StructuredTaskScope}
     * subtask does not inherit it: subtasks inherit scoped values, not thread-locals. */
    @SuppressWarnings("ThreadLocalUsage") // one frame per thread: a binding is closed on its binding thread
    private final ThreadLocal<Frame> currentFrame = new ThreadLocal<>();

    /** A request captured on one thread, to be bound on another with {@link #bind}. Opaque: only {@link #capture}
     * creates one. */
    public static final class Captured {
        /** The capture of an inactive context: binding it leaves the context inactive. */
        public static final Captured NONE = new Captured(null);

        final RequestContextState state;

        private Captured(RequestContextState state) {
            this.state = state;
        }
    }

    /** A binding installed by {@link #bind}; closed on the thread that installed it. */
    public interface Binding extends AutoCloseable {
        @Override
        void close();
    }

    /** A binding frame: the bound state wins while the {@link ScopedValue} state is the one visible when the
     * frame was installed, so a {@link #runInScope} opened inside takes over. */
    private static final class Frame {
        final Frame previous;
        final RequestContextState scopeState; // the ScopedValue state visible at install, null if none
        RequestContextState boundState; // the captured state, or a state owned by the frame
        boolean owned; // true when {@link #activate} made the state inside the frame

        Frame(Frame previous, RequestContextState scopeState, RequestContextState boundState) {
            this.previous = previous;
            this.scopeState = scopeState;
            this.boundState = boundState;
        }
    }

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

    /** The current state, or {@code null} when neither a scope, a binding nor this thread activated the context. */
    private RequestContextState currentState() {
        var scopeState = STATE.isBound() ? STATE.get() : null;
        var frame = currentFrame.get();
        if (frame != null && frame.scopeState == scopeState) {
            return frame.boundState;
        }
        return scopeState != null ? scopeState : threadState.get();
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
            if (!state.active) {
                throw new ContextNotActiveException("RequestScope is not active");
            }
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
            if (!state.active) {
                throw new ContextNotActiveException("RequestScope is not active");
            }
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

    /**
     * Captures the current request, to be bound on another thread with {@link #bind}. The capture is the same
     * state object, not a copy: bindings share its instances under its lock, and closing a binding never destroys
     * them. A captured request that has ended stays ended: bean access throws {@link ContextNotActiveException}.
     *
     * @return the captured request, or {@link Captured#NONE} when the context is not active
     */
    public Captured capture() {
        var state = currentState();
        if (state == null || !state.active) {
            return Captured.NONE;
        }
        return new Captured(state);
    }

    /**
     * Binds a captured request to the current thread. The binding wins over the scope-bound request while the
     * {@link ScopedValue} state is the one visible when it was installed; a {@link #runInScope} opened inside
     * takes over. A {@code StructuredTaskScope} subtask forked inside a binding does not inherit it: the frame
     * is a {@code ThreadLocal}, and subtasks inherit scoped values, not thread-locals.
     *
     * <p>Several threads may bind one captured request at the same time. {@code close()} a second time, on
     * another thread than the one that bound it, or when another binding is still open inside it, throws
     * {@link IllegalStateException} and changes nothing. {@code close()} restores the previous binding frame;
     * it destroys a state that {@link #activate} made inside the frame, never a captured one.
     */
    public Binding bind(Captured captured) {
        var scopeState = STATE.isBound() ? STATE.get() : null;
        var frame = new Frame(currentFrame.get(), scopeState, captured.state);
        currentFrame.set(frame);
        return new FrameBinding(frame);
    }

    /** The binding of one frame: {@code close()} is checked first, and changes nothing when it is refused. */
    private final class FrameBinding implements Binding {
        private final Frame frame;
        private final Thread bindThread = Thread.currentThread();
        private boolean closed;

        private FrameBinding(Frame frame) {
            this.frame = frame;
        }

        @Override
        public void close() {
            checkClosable();
            closed = true;
            try {
                if (frame.owned && frame.boundState != null) {
                    endState(frame.boundState);
                }
            } finally {
                if (frame.previous != null) {
                    currentFrame.set(frame.previous);
                } else {
                    currentFrame.remove();
                }
            }
        }

        private void checkClosable() {
            if (closed) {
                throw new IllegalStateException("The binding is already closed");
            }
            if (!Thread.currentThread().equals(bindThread)) {
                throw new IllegalStateException("The binding is closed on another thread than the one that bound it");
            }
            if (currentFrame.get() != frame) {
                throw new IllegalStateException("The binding is not the innermost one");
            }
            var scopeState = STATE.isBound() ? STATE.get() : null;
            if (frame.scopeState != scopeState) {
                throw new IllegalStateException("The binding is closed inside a different scope");
            }
        }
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

    /** Activates the context for the current scope, a binding frame, or else for the current thread. */
    public void activate() {
        var scopeState = STATE.isBound() ? STATE.get() : null;
        var frame = currentFrame.get();
        RequestContextState state;
        if (frame != null && frame.scopeState == scopeState) {
            // Inside a frame that wins
            state = stateInFrame(frame);
            if (state == null) {
                return;
            }
        } else if (scopeState != null) {
            state = scopeState;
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

    /** Inside a binding frame that wins: prepares the activation the frame owns. Returns the state to
     * activate, or {@code null} when the captured state is active: it is shared, never cleared or
     * re-initialized here. */
    private static RequestContextState stateInFrame(Frame frame) {
        if (frame.boundState == null || !frame.boundState.active) {
            var state = new RequestContextState();
            frame.boundState = state;
            frame.owned = true;
            return state;
        }
        return null;
    }

    /** Destroys the instances of a request, then those their destruction created, round after round. */
    private static void destroyAll(RequestContextState state) {
        for (int round = 0; round < DESTRUCTION_ROUNDS; round++) {
            List<Contextual<?>> contextuals;
            state.lock.lock();
            try {
                if (state.instances.isEmpty()) {
                    // No instance left: close the door under the same lock, so a bound thread
                    // cannot create one before endState marks the state inactive.
                    state.active = false;
                    return;
                }
                contextuals = new ArrayList<>(state.instances.keySet());
            } finally {
                state.lock.unlock();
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
     *
     * <p>On a captured state bound by a frame, does nothing: the instances belong to the capture, not to
     * this thread.</p>
     */
    public void deactivate() {
        var scopeState = STATE.isBound() ? STATE.get() : null;
        var frame = currentFrame.get();
        boolean frameWins = frame != null && frame.scopeState == scopeState;
        if (frameWins && frame.boundState != null && !frame.owned) {
            return; // deactivate() on a captured state does nothing
        }
        var state = currentState();
        if (state == null) {
            return;
        }
        try {
            endState(state);
        } finally {
            if (!frameWins && !STATE.isBound()) {
                threadState.remove();
            }
        }
    }

    /** Ends a request: fires the events, destroys the instances, marks the state inactive. */
    private void endState(RequestContextState state) {
        boolean wasActive = state.active;
        try {
            if (wasActive) {
                fire(BeforeDestroyed.Literal.REQUEST);
            }
            destroyAll(state);
        } finally {
            state.lock.lock();
            try {
                state.instances.clear();
                state.active = false;
            } finally {
                state.lock.unlock();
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

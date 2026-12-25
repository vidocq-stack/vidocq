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
package io.vidocq.kerckhoffs.api;

import java.security.Principal;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The caller identity of the current thread, for the containers that run work on
 * a thread other than the request thread — managed executors, {@code @Asynchronous}
 * (Jakarta Concurrency, huygens PLAN.md H6).
 *
 * <p>On the web path nothing changes: no overlay is bound, and the caller remains
 * the principal of the request being served, read through the fallback the web
 * layer registers at deployment start ({@link #fallback(Supplier)}). A container
 * that runs a task on another thread captures the caller with
 * {@link #currentCaller()} on the submitting thread and binds it on the execution
 * thread with {@link #bind(Optional)} for the duration of the task; binding
 * {@link Optional#empty()} is the cleared security context — unauthenticated.
 *
 * <p>Roles are not part of the capture: the servlet API cannot enumerate them and
 * authorization (kerckhoffs K3) is not written yet, so a thread running under a
 * bound overlay fails role checks closed.
 */
public final class CallerContext {

    /** The overlay bound on the current thread; {@code null} when none is bound. */
    private static final ThreadLocal<Binding> OVERLAY = new ThreadLocal<>();

    /** Where the request-derived caller comes from; empty until the web layer registers it. */
    private static final AtomicReference<Supplier<Optional<Principal>>> FALLBACK =
            new AtomicReference<>(Optional::empty);

    /** A bound caller; the overlay holds one per thread, {@code null} meaning no overlay. */
    private record Binding(Optional<Principal> caller) {
    }

    private CallerContext() {
    }

    /**
     * The caller of the current thread: the overlay bound by {@link #bind(Optional)}
     * when one is bound, else the registered fallback — the principal of the request
     * being served on the web path — else empty.
     */
    public static Optional<Principal> currentCaller() {
        Binding binding = OVERLAY.get();
        return binding != null ? binding.caller() : FALLBACK.get().get();
    }

    /**
     * Whether an overlay is bound on the current thread. Role checks fail closed
     * while one is bound: the capture carries no roles.
     */
    public static boolean isBound() {
        return OVERLAY.get() != null;
    }

    /**
     * Registers where the request-derived caller comes from. Called once by the web
     * layer at deployment start; until then — and without any web layer — the
     * fallback is empty.
     *
     * @param source the request-derived caller of the current thread
     */
    public static void fallback(Supplier<Optional<Principal>> source) {
        FALLBACK.set(Objects.requireNonNull(source, "source"));
    }

    /**
     * Binds the caller on the current thread for the duration of a task, and returns
     * the restorer that puts the previous binding back.
     *
     * @param caller the caller to bind; {@link Optional#empty()} is the cleared
     *               security context (unauthenticated)
     * @return the restorer, to call exactly once on the same thread
     */
    public static Restorer bind(Optional<Principal> caller) {
        Objects.requireNonNull(caller, "caller");
        Binding previous = OVERLAY.get();
        OVERLAY.set(new Binding(caller));
        return () -> {
            if (previous == null) {
                OVERLAY.remove();
            } else {
                OVERLAY.set(previous);
            }
        };
    }

    /** The restorer of a {@link #bind(Optional)}: puts the previous binding back. */
    public interface Restorer {

        /** Puts the previous binding back; exactly once, on the thread that bound. */
        void endContext();
    }
}

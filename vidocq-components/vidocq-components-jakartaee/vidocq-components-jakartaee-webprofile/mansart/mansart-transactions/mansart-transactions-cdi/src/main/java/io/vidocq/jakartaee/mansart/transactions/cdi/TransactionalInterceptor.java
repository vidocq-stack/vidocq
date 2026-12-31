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
package io.vidocq.jakartaee.mansart.transactions.cdi;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;
import jakarta.transaction.InvalidTransactionException;
import jakarta.transaction.Status;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionRequiredException;
import jakarta.transaction.Transactional;
import jakarta.transaction.TransactionalException;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Interceptor implementing {@link Transactional} for the six TxType values defined by
 * Jakarta Transactions 2.0 §3.7 :
 *
 * <ul>
 *   <li><b>REQUIRED</b>      — join the active TX, otherwise begin one (default).</li>
 *   <li><b>REQUIRES_NEW</b>  — suspend any active TX, begin a new one, resume the original after.</li>
 *   <li><b>MANDATORY</b>     — fail with {@link TransactionalException} if no active TX.</li>
 *   <li><b>NEVER</b>         — fail with {@link TransactionalException} if an active TX exists.</li>
 *   <li><b>NOT_SUPPORTED</b> — suspend any active TX, run without one, resume after.</li>
 *   <li><b>SUPPORTS</b>      — run inside the active TX if any, otherwise without.</li>
 * </ul>
 *
 * <p>Rollback rules (§3.7.1) — an exception {@code E} from the wrapped invocation triggers
 * rollback iff :
 * <ol>
 *   <li>no class in {@code dontRollbackOn} is assignable from {@code E}, AND</li>
 *   <li>either some class in {@code rollbackOn} is assignable from {@code E},
 *       OR {@code E} is a {@link RuntimeException} or {@link Error}.</li>
 * </ol>
 *
 * <p>Priority sits at {@link Interceptor.Priority#PLATFORM_BEFORE} + 200 so it runs before
 * application interceptors but does not collide with the platform reservation range.
 */
@Interceptor
@Transactional
@Priority(Interceptor.Priority.PLATFORM_BEFORE + 200)
public class TransactionalInterceptor {

    @Inject // NOSONAR java:S6813 - the five public subclasses (one per TxType) declare no constructor and the container injects this field: constructor injection would change the public constructors of published types, frozen for 1.x
    TransactionManager tm;

    @AroundInvoke
    public Object invoke(InvocationContext ic) throws Exception {
        Transactional ann = resolveAnnotation(ic);
        Transactional.TxType type = ann.value();

        return switch (type) {
            case REQUIRED      -> required(ic, ann);
            case REQUIRES_NEW  -> requiresNew(ic, ann);
            case MANDATORY     -> mandatory(ic, ann);
            case NEVER         -> never(ic);
            case NOT_SUPPORTED -> notSupported(ic);
            case SUPPORTS      -> supports(ic, ann);
        };
    }

    private Object required(InvocationContext ic, Transactional ann) throws Exception {
        if (isActive()) {
            return executeJoining(ic, ann);
        }
        return requiresNew(ic, ann);
    }

    /**
     * Sets aside the transaction bound to the thread, whatever its status: a transaction that is complete stays bound
     * while its synchronizations are told, and an observer of {@code AFTER_SUCCESS} that writes an audit in a
     * transaction of its own runs right then (Vidocq/vidocq#1239).
     */
    private Object requiresNew(InvocationContext ic, Transactional ann) throws Exception {
        Transaction suspended = tm.getTransaction() != null ? tm.suspend() : null;
        try {
            return executeWithOwnTx(ic, ann);
        } finally {
            if (suspended != null) tm.resume(suspended);
        }
    }

    private Object mandatory(InvocationContext ic, Transactional ann) throws Exception {
        if (!isActive()) {
            throw new TransactionalException("@Transactional(MANDATORY) requires an active TX",
                    new TransactionRequiredException());
        }
        return executeJoining(ic, ann);
    }

    private Object never(InvocationContext ic) throws Exception {
        if (isActive()) {
            throw new TransactionalException("@Transactional(NEVER) forbids an active TX",
                    new InvalidTransactionException());
        }
        return ic.proceed();
    }

    private Object notSupported(InvocationContext ic) throws Exception {
        Transaction suspended = isActive() ? tm.suspend() : null;
        try {
            return ic.proceed();
        } finally {
            if (suspended != null) tm.resume(suspended);
        }
    }

    private Object supports(InvocationContext ic, Transactional ann) throws Exception {
        if (isActive()) {
            return executeJoining(ic, ann);
        }
        return ic.proceed();
    }

    /** Joins an existing TX — never commits or rolls back, just sets rollback-only on bad
     *  exceptions so the outer caller's commit observes the marking. */
    private Object executeJoining(InvocationContext ic, Transactional ann) throws Exception {
        boolean handled = false;
        try {
            Object result = ic.proceed();
            handled = true;
            return result;
        } catch (Exception e) {
            handled = true;
            if (shouldRollback(e, ann)) {
                markRollbackOnly(e);
            }
            throw e;
        } finally {
            // An Error went through: it always marks, and is never caught (MANSART-054).
            if (!handled) markRollbackOnly(null);
        }
    }

    /** Marks the transaction; the caller gets its own failure, never the one of the marking (MANSART-053). */
    private void markRollbackOnly(Exception failure) {
        try {
            tm.setRollbackOnly();
        } catch (Exception markEx) {
            if (failure != null) failure.addSuppressed(markEx);
        }
    }

    /** Owns the TX from begin to commit/rollback. */
    private Object executeWithOwnTx(InvocationContext ic, Transactional ann) throws Exception {
        tm.begin();
        boolean handled = false;
        try {
            Object result;
            try {
                result = ic.proceed();
            } catch (Exception e) {
                handled = true;
                endAfterFailure(e, ann);
                throw e;
            }
            handled = true;
            if (tm.getStatus() == Status.STATUS_MARKED_ROLLBACK) {
                tm.rollback();
            } else {
                tm.commit();
            }
            return result;
        } finally {
            // An Error went through: it ends the transaction too, by a rollback, or the transaction
            // stays bound to the thread with its connections (MANSART-054).
            if (!handled) safeRollback();
        }
    }

    /** Rolls back on a rollback trigger or a rollback-only mark; commits on any other exception. */
    private void endAfterFailure(Exception e, Transactional ann) {
        try {
            if (shouldRollback(e, ann) || tm.getStatus() == Status.STATUS_MARKED_ROLLBACK) {
                safeRollback();
            } else {
                tm.commit();
            }
        } catch (Exception endEx) {
            e.addSuppressed(endEx);
        }
    }

    private void safeRollback() {
        try { tm.rollback(); } catch (Exception _) { /* best effort */ }
    }

    private boolean isActive() throws SystemException {
        return tm.getStatus() == Status.STATUS_ACTIVE
            || tm.getStatus() == Status.STATUS_MARKED_ROLLBACK;
    }

    static boolean shouldRollback(Throwable e, Transactional ann) {
        // Spec §3.7.1 — dontRollbackOn wins over rollbackOn AND the default.
        for (Class<?> c : ann.dontRollbackOn()) {
            if (c.isInstance(e)) return false;
        }
        for (Class<?> c : ann.rollbackOn()) {
            if (c.isInstance(e)) return true;
        }
        return e instanceof RuntimeException || e instanceof Error;
    }

    /** The bindings already resolved, per target class and method: annotations do not change once loaded. */
    private static final ClassValue<Map<Method, Transactional>> BINDINGS = new ClassValue<>() {
        @Override
        protected Map<Method, Transactional> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private static Transactional resolveAnnotation(InvocationContext ic) {
        Object target = ic.getTarget();
        return binding(target == null ? null : target.getClass(), ic.getMethod());
    }

    /** The binding of {@code method} called on a {@code targetClass}, resolved once and then cached. */
    static Transactional binding(Class<?> targetClass, Method method) {
        if (targetClass == null || method == null) {
            return resolve(targetClass, method);
        }
        return BINDINGS.get(targetClass).computeIfAbsent(method, m -> resolve(targetClass, m));
    }

    /** The bindings cached for {@code targetClass}. Visible for tests. */
    static Map<Method, Transactional> cachedBindings(Class<?> targetClass) {
        return BINDINGS.get(targetClass);
    }

    /** Resolve @Transactional from the method, then the target class hierarchy. Falls back to
     *  the {@link #DEFAULT} (REQUIRED, no override) if none is found — defensive : the interceptor
     *  is only triggered when @Transactional is present somewhere, so this branch is essentially
     *  unreachable in CDI. */
    private static Transactional resolve(Class<?> targetClass, Method m) {
        if (m != null) {
            Transactional ann = m.getAnnotation(Transactional.class);
            if (ann != null) return ann;
        }
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            Transactional ann = c.getAnnotation(Transactional.class);
            if (ann != null) return ann;
        }
        return DEFAULT;
    }

    private static final Transactional DEFAULT = new DefaultTransactional();

    private record DefaultTransactional() implements Transactional {
        @Override public Class<? extends java.lang.annotation.Annotation> annotationType() {
            return Transactional.class;
        }
        @Override public Transactional.TxType value() { return Transactional.TxType.REQUIRED; }
        @Override public Class[] rollbackOn()     { return new Class[0]; }
        @Override public Class[] dontRollbackOn() { return new Class[0]; }
    }
}

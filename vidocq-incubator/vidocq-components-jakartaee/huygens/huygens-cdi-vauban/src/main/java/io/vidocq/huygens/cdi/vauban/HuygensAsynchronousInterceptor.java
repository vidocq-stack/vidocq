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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.huygens.core.MaxAsyncExempt;
import jakarta.annotation.Priority;
import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.Schedule;
import jakarta.enterprise.concurrent.Trigger;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import javax.naming.InitialContext;
import javax.naming.NamingException;

/**
 * H4 (PLAN.md): the {@link Asynchronous} interceptor. The method call is submitted to
 * the injected {@link ManagedExecutorService} — which captures the caller's thread
 * context at submission and runs the call on a virtual thread — and the returned
 * {@link CompletableFuture} completes with the method's result or exception.
 *
 * <p>The {@code executor} attribute of {@code @Asynchronous} (a JNDI name) is
 * resolved against the naming of the container (PLAN.md point 2): the default
 * reference ({@code java:comp/DefaultManagedExecutorService}) is served by the
 * injected default bean, with or without naming; any other name is looked up once
 * and cached, and must name a {@link ManagedExecutorService} — a
 * {@link ManagedScheduledExecutorService} qualifies, and repeated calls
 * ({@code runAt}) then schedule on it. The {@code runAt} schedules are honored: the method
 * runs at the scheduled times on the default managed scheduled executor, until
 * its future is completed, it returns a non-null result, or it raises an
 * exception (spec javadoc of {@code @Asynchronous#runAt()}).
 */
@Interceptor
@Asynchronous
// Spec javadoc of @Asynchronous: the product assigns this interceptor the priority
// PLATFORM_BEFORE + 5, so that lower-priority interceptors such as @Transactional run
// on the thread where the asynchronous method executes, not on the submitting thread.
@Priority(Interceptor.Priority.PLATFORM_BEFORE + 5)
public class HuygensAsynchronousInterceptor {

    /** The default executor reference, served by the injected bean (spec javadoc of {@code executor()}). */
    private static final String DEFAULT_EXECUTOR = "java:comp/DefaultManagedExecutorService";

    @Inject
    ManagedExecutorService executor;

    @Inject
    ManagedScheduledExecutorService scheduledExecutor;

    /** The executors resolved by name, each looked up once (PLAN.md point 2). */
    private final Map<String, ManagedExecutorService> resolved = new ConcurrentHashMap<>();

    public HuygensAsynchronousInterceptor() {
        // No state of its own: the container injects the executors.
    }

    @AroundInvoke
    public Object asynchronous(InvocationContext ctx) {
        Class<?> returnType = ctx.getMethod().getReturnType();
        boolean voidReturn = returnType == void.class || returnType == Void.class;
        if (!voidReturn && !Future.class.isAssignableFrom(returnType)
                && !CompletionStage.class.isAssignableFrom(returnType)) {
            // Spec javadoc of @Asynchronous: UnsupportedOperationException for other return types.
            throw new UnsupportedOperationException("@Asynchronous method " + ctx.getMethod()
                    + " must return void, Future or CompletionStage");
        }
        Asynchronous annotation = ctx.getMethod().getAnnotation(Asynchronous.class);
        if (annotation == null) {
            // Spec javadoc of @Asynchronous: UnsupportedOperationException when the annotation
            // is placed at the class level; applications must use method level only.
            throw new UnsupportedOperationException("@Asynchronous must annotate the method "
                    + ctx.getMethod() + ", not its class");
        }
        ManagedExecutorService selected = executorFor(annotation);
        CompletableFuture<Object> future = selected.newIncompleteFuture();
        Schedule[] schedules = annotation.runAt();
        if (schedules.length == 0) {
            selected.execute(() -> invokeOnce(ctx, future));
        } else {
            scheduleRepeatedly(ctx, future, schedules, scheduledExecutorFor(selected));
        }
        return voidReturn ? null : future;
    }

    /**
     * The executor of the call (PLAN.md point 2): the injected default bean for the
     * default reference, otherwise the {@link ManagedExecutorService} the
     * {@code executor} attribute names, looked up once and cached.
     */
    private ManagedExecutorService executorFor(Asynchronous annotation) {
        String name = annotation.executor();
        if (DEFAULT_EXECUTOR.equals(name)) {
            return executor;
        }
        return resolved.computeIfAbsent(name, this::lookup);
    }

    /**
     * The scheduled executor of a repeated call: the named resource when it is a
     * {@link ManagedScheduledExecutorService}, the injected default otherwise.
     */
    private ManagedScheduledExecutorService scheduledExecutorFor(ManagedExecutorService selected) {
        return selected instanceof ManagedScheduledExecutorService scheduled ? scheduled : scheduledExecutor;
    }

    /** The executor a name refers to, or the rejection the spec mandates when it cannot run the call. */
    private ManagedExecutorService lookup(String name) {
        Object lookedUp;
        try {
            lookedUp = new InitialContext().lookup(name);
        } catch (NamingException e) {
            // Spec javadoc of @Asynchronous: RejectedExecutionException when it is evident
            // upfront that the call cannot be accepted, e.g. an invalid JNDI name.
            throw new RejectedExecutionException("@Asynchronous executor '" + name + "' cannot be resolved: "
                    + e.getMessage(), e);
        }
        if (lookedUp instanceof ManagedExecutorService service) {
            return service;
        }
        throw new RejectedExecutionException("@Asynchronous executor '" + name
                + "' does not name a ManagedExecutorService: " + lookedUp);
    }

    /**
     * One execution, without a schedule: the body completes the future through
     * {@code Asynchronous.Result.complete(...)}, per the spec, or its return value does.
     */
    @SuppressWarnings("java:S1181") // Throwable is deliberate: an Error from the method body must complete the future exceptionally, not escape
    private void invokeOnce(InvocationContext ctx, CompletableFuture<Object> future) {
        // The ThreadLocal carries the future on the execution thread.
        Asynchronous.Result.setFuture(future);
        try {
            Object bodyResult = ctx.proceed();
            if (!future.isDone()) {
                complete(future, bodyResult);
            }
        } catch (Throwable t) {
            future.completeExceptionally(t);
        } finally {
            Asynchronous.Result.setFuture(null);
        }
    }

    /**
     * Scheduled executions ({@code runAt}): the method runs at the scheduled times
     * until its future is completed, it returns a non-null result, or it raises an
     * exception — a single future represents all the executions (spec javadoc of
     * {@code @Asynchronous#runAt()}). A null return with the future not done continues
     * at the next scheduled time; the next run time is computed after each execution,
     * so executions never overlap.
     */
    @SuppressWarnings("java:S1181") // Throwable is deliberate: an Error from the method body must complete the future exceptionally and stop the schedule
    private void scheduleRepeatedly(InvocationContext ctx, CompletableFuture<Object> future, Schedule[] schedules,
            ManagedScheduledExecutorService scheduledExecutor) {
        List<Trigger> triggers = new ArrayList<>();
        for (Schedule schedule : schedules) {
            triggers.add(ScheduleTriggers.toTrigger(schedule));
        }
        Trigger trigger = triggers.size() == 1 ? triggers.get(0) : ScheduleTriggers.composite(triggers);
        AtomicReference<ScheduledFuture<?>> holder = new AtomicReference<>();
        // Spec javadoc of maxAsync: the bound does not apply to tasks scheduled via runAt.
        MaxAsyncExempt task = () -> {
            if (future.isDone()) {
                cancel(holder);
                return;
            }
            Asynchronous.Result.setFuture(future);
            try {
                Object bodyResult = ctx.proceed();
                if (future.isDone()) {
                    cancel(holder); // the body completed the future through Asynchronous.Result
                } else if (bodyResult != null) {
                    complete(future, bodyResult); // a non-null return stops the schedule
                    cancel(holder);
                }
                // a null return with the future not done: continue at the next scheduled time
            } catch (Throwable t) {
                future.completeExceptionally(t);
                cancel(holder);
            } finally {
                Asynchronous.Result.setFuture(null);
            }
        };
        holder.set(scheduledExecutor.schedule(task, trigger));
        if (future.isDone()) {
            cancel(holder); // the first run may have raced ahead of the holder
        }
    }

    private static void cancel(AtomicReference<ScheduledFuture<?>> holder) {
        ScheduledFuture<?> scheduled = holder.get();
        if (scheduled != null) {
            scheduled.cancel(false);
        }
    }

    /** Completes the future with the body's return value, unwrapping a returned future. */
    private static void complete(CompletableFuture<Object> future, Object bodyResult) {
        if (bodyResult instanceof CompletableFuture<?> inner) {
            inner.whenComplete((value, error) -> {
                if (error != null) {
                    future.completeExceptionally(unwrap(error));
                } else {
                    future.complete(value);
                }
            });
        } else {
            future.complete(bodyResult);
        }
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
    }
}

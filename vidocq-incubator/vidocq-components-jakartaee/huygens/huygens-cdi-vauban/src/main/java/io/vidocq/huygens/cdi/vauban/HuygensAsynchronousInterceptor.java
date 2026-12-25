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

import jakarta.annotation.Priority;
import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;

/**
 * H4 (PLAN.md): the {@link Asynchronous} interceptor. The method call is submitted to
 * the injected {@link ManagedExecutorService} — which captures the caller's thread
 * context at submission and runs the call on a virtual thread — and the returned
 * {@link CompletableFuture} completes with the method's result or exception.
 *
 * <p>The {@code executor} attribute of {@code @Asynchronous} (a JNDI name) is not
 * resolved yet: the default executor is injected; named executors arrive with the
 * definition annotations and JNDI binding (PLAN.md H4/H5).
 */
@Interceptor
@Asynchronous
@Priority(Interceptor.Priority.PLATFORM_BEFORE + 200)
public class HuygensAsynchronousInterceptor {

    @Inject
    ManagedExecutorService executor;

    public HuygensAsynchronousInterceptor() {
    }

    @AroundInvoke
    public Object asynchronous(InvocationContext ctx) {
        Class<?> returnType = ctx.getMethod().getReturnType();
        boolean voidReturn = returnType == void.class || returnType == Void.class;
        if (!voidReturn && !Future.class.isAssignableFrom(returnType)
                && !CompletionStage.class.isAssignableFrom(returnType)) {
            throw new IllegalStateException("@Asynchronous method " + ctx.getMethod()
                    + " must return void, Future or CompletionStage");
        }
        CompletableFuture<Object> future = executor.newIncompleteFuture();
        executor.execute(() -> {
            // The body completes this very future through Asynchronous.Result.complete(...),
            // per the spec; the ThreadLocal carries it on the execution thread.
            Asynchronous.Result.setFuture(future);
            try {
                Object bodyResult = ctx.proceed();
                if (!future.isDone()) {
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
            } catch (Throwable t) {
                future.completeExceptionally(t);
            } finally {
                Asynchronous.Result.setFuture(null);
            }
        });
        return voidReturn ? null : future;
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
    }
}

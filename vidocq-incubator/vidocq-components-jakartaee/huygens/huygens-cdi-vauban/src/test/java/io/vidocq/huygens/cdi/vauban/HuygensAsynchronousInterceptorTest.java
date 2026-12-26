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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.core.Huygens;
import jakarta.interceptor.InvocationContext;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * H4 (PLAN.md): the {@code @Asynchronous} interceptor logic, tested without a container
 * — a fake {@link InvocationContext} stands in for the CDI one.
 */
class HuygensAsynchronousInterceptorTest {

    private static final long TIMEOUT_SECONDS = 5;

    public static class Target {
        private final RecordingProvider provider;
        final java.util.concurrent.CountDownLatch touched = new java.util.concurrent.CountDownLatch(1);

        public Target(RecordingProvider provider) {
            this.provider = provider;
        }

        /** The body completes the container-supplied future, per the spec javadoc. */
        @jakarta.enterprise.concurrent.Asynchronous
        public CompletableFuture<String> greet(String name) {
            return jakarta.enterprise.concurrent.Asynchronous.Result.complete(
                    provider.state.get() + ":" + name + ":" + Thread.currentThread().isVirtual());
        }

        @jakarta.enterprise.concurrent.Asynchronous
        public void touch() {
            touched.countDown();
        }

        @jakarta.enterprise.concurrent.Asynchronous
        public CompletableFuture<String> boom() {
            throw new IllegalStateException("boom");
        }

        @jakarta.enterprise.concurrent.Asynchronous
        public int number() {
            return 42;
        }

        @jakarta.enterprise.concurrent.Asynchronous(executor = "java:module/concurrent/NoSuchExecutor")
        public CompletableFuture<String> named() {
            return CompletableFuture.completedFuture("named");
        }
    }

    /** A bean carrying the annotation at class level, which the spec refuses. */
    @jakarta.enterprise.concurrent.Asynchronous
    public static class ClassLevelTarget {
        public void touch() {
            // Empty on purpose: the interceptor must refuse the call before the body runs.
        }
    }

    /** Minimal {@link InvocationContext}: proceed() invokes the method on the target. */
    static final class TestInvocationContext implements InvocationContext {
        private final Object target;
        private final Method method;
        private final Object[] parameters;

        TestInvocationContext(Object target, String methodName, Class<?>[] signature, Object... args) {
            this.target = target;
            try {
                this.method = target.getClass().getMethod(methodName, signature);
            } catch (NoSuchMethodException e) {
                throw new IllegalArgumentException(e);
            }
            this.parameters = args;
        }

        @Override
        public Object getTarget() {
            return target;
        }

        @Override
        public Object getTimer() {
            return null;
        }

        @Override
        public Method getMethod() {
            return method;
        }

        @Override
        public Constructor<?> getConstructor() {
            return null;
        }

        @Override
        public Object[] getParameters() {
            return parameters;
        }

        @Override
        public void setParameters(Object[] params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, Object> getContextData() {
            return Map.of();
        }

        @Override
        public Object proceed() throws Exception {
            try {
                return method.invoke(target, parameters);
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof Exception cause) {
                    throw cause;
                }
                throw e;
            }
        }
    }

    private static HuygensAsynchronousInterceptor interceptorWith(RecordingProvider provider) {
        var interceptor = new HuygensAsynchronousInterceptor();
        interceptor.executor = Huygens.defaultManagedExecutorService(List.of(provider));
        return interceptor;
    }

    @Test
    void theCallRunsAsynchronouslyAndTheFutureCompletesWithTheResult() throws Exception {
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        provider.state.set("alice");
        var ctx = new TestInvocationContext(new Target(provider), "greet",
                new Class<?>[] {String.class}, "bob");
        // the interceptor captures the caller's context synchronously, at submission
        var result = interceptor.asynchronous(ctx);
        provider.state.set("bob");

        assertTrue(result instanceof CompletableFuture);
        // the call ran on a virtual thread, under the caller's captured context
        assertEquals("alice:bob:true", ((CompletableFuture<?>) result).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void aVoidMethodReturnsNullAndStillRuns() throws Exception {
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        var target = new Target(provider);
        var ctx = new TestInvocationContext(target, "touch", new Class<?>[0]);

        assertNull(interceptor.asynchronous(ctx));
        assertTrue(target.touched.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the void body ran asynchronously");
    }

    @Test
    void exceptionsCompleteTheFutureExceptionally() {
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        var ctx = new TestInvocationContext(new Target(provider), "boom", new Class<?>[0]);

        var result = (CompletableFuture<?>) interceptor.asynchronous(ctx);
        var thrown = assertThrows(ExecutionException.class,
                () -> result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(thrown.getCause() instanceof IllegalStateException,
                "the method's own exception, not a wrapper: " + thrown.getCause());
    }

    @Test
    void aNonFutureReturnTypeIsRefused() {
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        var ctx = new TestInvocationContext(new Target(provider), "number", new Class<?>[0]);

        // Spec javadoc of @Asynchronous: UnsupportedOperationException for other return types.
        assertThrows(UnsupportedOperationException.class, () -> interceptor.asynchronous(ctx));
    }

    @Test
    void aClassLevelAnnotationIsRefused() {
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        var ctx = new TestInvocationContext(new ClassLevelTarget(), "touch", new Class<?>[0]);

        // Spec javadoc of @Asynchronous: UnsupportedOperationException when the annotation
        // is placed at the class level; applications must use method level only.
        assertThrows(UnsupportedOperationException.class, () -> interceptor.asynchronous(ctx));
    }

    @Test
    void anExecutorNameTheNamingCannotResolveIsRejected() {
        // No InitialContextFactory is installed in this test runtime: the named
        // executor cannot be looked up. Spec javadoc of @Asynchronous: the product
        // raises RejectedExecutionException when it is evident upfront that the call
        // cannot be accepted, for example if the JNDI name is not valid.
        var provider = new RecordingProvider();
        var interceptor = interceptorWith(provider);
        var ctx = new TestInvocationContext(new Target(provider), "named", new Class<?>[0]);

        var failure = assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> interceptor.asynchronous(ctx));
        assertTrue(failure.getMessage().contains("java:module/concurrent/NoSuchExecutor"),
                "the message names the unresolvable reference: " + failure.getMessage());
    }
}

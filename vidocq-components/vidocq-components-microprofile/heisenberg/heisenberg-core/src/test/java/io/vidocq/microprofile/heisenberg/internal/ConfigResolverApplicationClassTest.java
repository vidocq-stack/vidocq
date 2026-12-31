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
package io.vidocq.microprofile.heisenberg.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.eclipse.microprofile.faulttolerance.CircuitBreaker;
import org.eclipse.microprofile.faulttolerance.Fallback;
import org.eclipse.microprofile.faulttolerance.FallbackHandler;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.junit.jupiter.api.Test;

/**
 * The classes a property names ({@code Retry/abortOn}, {@code Fallback/value}, ...) are classes of the application,
 * which the class loader of Heisenberg does not see in a Vidocq application or on an application server
 * (BUG-20261205-50). MP FT 4.1, "Config Fault Tolerance parameters": "All of the parameters are configurable."
 */
class ConfigResolverApplicationClassTest {

    private static final String BEAN = "com.acme.Stock";
    private static final String FAILURE = "com.acme.OutOfStock";
    private static final String HANDLER = "com.acme.EmptyShelf";

    /** An application's class loader: the classes exist there, and nowhere else. */
    private static final class ApplicationLoader extends ClassLoader {
        private final Map<String, byte[]> classes = new HashMap<>();

        ApplicationLoader() {
            super(ConfigResolverApplicationClassTest.class.getClassLoader());
        }

        ApplicationLoader with(String name, Class<?> superclass, Class<?>... interfaces) {
            classes.put(name, ClassFile.of().build(ClassDesc.of(name), type -> {
                type.withSuperclass(describe(superclass));
                type.withInterfaceSymbols(java.util.Arrays.stream(interfaces)
                        .map(ConfigResolverApplicationClassTest::describe).toList());
                type.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC,
                        code -> code.aload(0)
                                .invokespecial(describe(superclass), ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                                .return_());
                type.withMethodBody("call", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC,
                        CodeBuilder::return_);
            }));
            return this;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    private static ClassDesc describe(Class<?> type) {
        return ClassDesc.of(type.getName());
    }

    /** The annotations of the guarded methods; the methods themselves belong to the application's bean. */
    static class Annotated {
        @Retry
        @CircuitBreaker
        @Fallback(fallbackMethod = "none")
        void call() {
            // carries the annotations only
        }
    }

    private static <A extends java.lang.annotation.Annotation> A annotation(Class<A> type) throws Exception {
        return Objects.requireNonNull(Annotated.class.getDeclaredMethod("call").getAnnotation(type));
    }

    private static Class<?> bean(ApplicationLoader application) throws ClassNotFoundException {
        return application.with(BEAN, Object.class).loadClass(BEAN);
    }

    @Test
    void anExceptionOfTheApplicationIsFoundThroughTheLoaderOfTheBean() throws Exception {
        ApplicationLoader application = new ApplicationLoader().with(FAILURE, RuntimeException.class);
        Class<?> bean = bean(application);
        Method call = bean.getMethod("call");
        TestConfig config = new TestConfig()
                .set(BEAN + "/call/Retry/abortOn", FAILURE)
                .set(BEAN + "/call/CircuitBreaker/skipOn", "java.io.IOException, " + FAILURE);

        RetryConfig retry = ConfigResolver.retryConfig(call, bean, annotation(Retry.class), config);
        CircuitBreakerConfig breaker =
                ConfigResolver.circuitBreakerConfig(call, bean, annotation(CircuitBreaker.class), config);

        assertEquals(1, retry.abortOn().length);
        assertSame(application.loadClass(FAILURE), retry.abortOn()[0]);
        assertSame(application.loadClass(FAILURE), breaker.skipOn()[1]);
    }

    @Test
    void aFallbackHandlerOfTheApplicationIsFoundThroughTheLoaderOfTheBean() throws Exception {
        ApplicationLoader application = new ApplicationLoader().with(HANDLER, Object.class, FallbackHandler.class);
        Class<?> bean = bean(application);
        TestConfig config = new TestConfig().set(BEAN + "/call/Fallback/value", HANDLER);

        FallbackConfig fallback =
                ConfigResolver.fallbackConfig(bean.getMethod("call"), bean, annotation(Fallback.class), config);

        assertSame(application.loadClass(HANDLER), fallback.fallbackHandlerClass());
    }

    /** A bean of a library whose loader does not see the application, which configures it. */
    @Test
    void theContextClassLoaderServesTheClassesTheLoaderOfTheBeanDoesNotSee() throws Exception {
        ApplicationLoader application = new ApplicationLoader().with(FAILURE, RuntimeException.class);
        Class<?> bean = bean(new ApplicationLoader());
        Method call = bean.getMethod("call");
        Retry retry = annotation(Retry.class);
        TestConfig config = new TestConfig().set("Retry/retryOn", FAILURE);
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        current.setContextClassLoader(application);
        try {
            assertSame(application.loadClass(FAILURE),
                    ConfigResolver.retryConfig(call, bean, retry, config).retryOn()[0]);
        } finally {
            current.setContextClassLoader(previous);
        }
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> ConfigResolver.retryConfig(call, bean, retry, config));
        assertTrue(unknown.getMessage().contains(FAILURE), unknown::getMessage);
    }
}

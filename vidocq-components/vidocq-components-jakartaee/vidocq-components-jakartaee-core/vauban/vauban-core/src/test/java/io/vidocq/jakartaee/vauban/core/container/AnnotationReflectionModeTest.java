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
package io.vidocq.jakartaee.vauban.core.container;

import io.vidocq.jakartaee.vauban.core.annotation.AnnotationReflection;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code -Dvauban.annotations.reflection} on an application compiled without the processor, as the classes of this
 * test are: {@code forbid} and a value that does not exist stop the start, where the bean used to run without its
 * interceptor (BUG-20261204-83).
 */
class AnnotationReflectionModeTest {

    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Marked {
        String value() default "";
    }

    @Marked("m")
    @Interceptor
    @Priority(Interceptor.Priority.APPLICATION)
    public static class MarkedInterceptor {
        @AroundInvoke
        public Object around(InvocationContext context) throws Exception {
            return "intercepted " + context.proceed();
        }
    }

    /** The binding is on the method: the start reads it to know whether something intercepts the bean. */
    @ApplicationScoped
    public static class MarkedBean {
        @Marked("m")
        public String call() {
            return "call";
        }
    }

    @Dependent
    public static class PlainBean {
        public String call() {
            return "call";
        }
    }

    private String previous;

    @BeforeEach
    void remember() {
        previous = System.getProperty(AnnotationReflection.PROPERTY);
    }

    @AfterEach
    void restore() {
        if (previous == null) {
            System.clearProperty(AnnotationReflection.PROPERTY);
        } else {
            System.setProperty(AnnotationReflection.PROPERTY, previous);
        }
    }

    private static VaubanContainerBuilder intercepted() {
        return VaubanContainer.builder().addBeanClass(MarkedInterceptor.class).addBeanClass(MarkedBean.class);
    }

    @Test
    @DisplayName("warn reflects, and the bean is intercepted")
    void warn() {
        System.setProperty(AnnotationReflection.PROPERTY, "warn");

        try (var container = intercepted().build()) {
            assertEquals("intercepted call", container.select(MarkedBean.class).call());
        }
    }

    @Test
    @DisplayName("forbid stops the start when the binding of a method needs reflection")
    void forbid() {
        System.setProperty(AnnotationReflection.PROPERTY, "forbid");
        var builder = intercepted();

        var refused = assertThrows(AnnotationReflection.ForbiddenException.class, builder::build);

        assertTrue(refused.getMessage().contains(Marked.class.getName()), refused.getMessage());
    }

    @Test
    @DisplayName("a value that does not exist stops the start, even when nothing would reflect")
    void unknownValue() {
        System.setProperty(AnnotationReflection.PROPERTY, "refuse");
        var builder = VaubanContainer.builder().addBeanClass(PlainBean.class);

        var refused = assertThrows(IllegalStateException.class, builder::build);

        assertEquals(AnnotationReflection.PROPERTY + " must be allow, warn or forbid, not refuse",
                refused.getMessage());
    }
}

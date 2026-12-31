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
package io.vidocq.jakartaee.vauban.api;

import jakarta.enterprise.context.spi.CreationalContext;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

/**
 * What the class Vauban generates for an intercepted bean, {@code <Bean>$$Intercepted}, calls to run the interceptors
 * of a method: the container implements it and hands it to the instance after creating it.
 *
 * <p>The generated class sits in the bean's module and names this type only, so that module reads Vauban's API and
 * never the container's implementation (Vidocq/vidocq#1175). An application neither implements nor calls it.</p>
 */
public interface InterceptionDriver {

    /**
     * Runs one call of an intercepted method: the target directly when no interceptor applies, the interceptor chain
     * otherwise.
     *
     * @param chains        the instance's chains, one per intercepted method, which the driver fills on first use
     * @param index         the method's slot in {@code chains}
     * @param classBindings the interceptor bindings of the bean class
     * @param method        the method's {@code $$super$} bridge
     * @param target        the intercepted instance
     * @param context       the creational context of the instance
     * @param args          the call's arguments, boxed; {@link #noArguments()} for a method without parameters
     * @param targetInvoker the subclass's glue, which calls the bean's own method
     * @return what the method returns, {@code null} for a {@code void} method
     * @throws Exception what the method or an interceptor throws, as it is
     */
    // S112 — CDI spec: what the target or an interceptor throws propagates as is.
    // S107 — the generated override passes its own state on every call; a parameter object would allocate per call.
    @SuppressWarnings({"java:S112", "java:S107"})
    Object intercept(List<?>[] chains, int index, Set<?> classBindings, Method method, Object target,
            CreationalContext<?> context, Object[] args, TargetInvoker targetInvoker) throws Exception;

    /** The argument array a generated override passes for a method without parameters: shared, never written. */
    static Object[] noArguments() {
        return NoArguments.EMPTY;
    }

    /** The call of the bean's own method, past the interceptors. */
    @FunctionalInterface
    interface TargetInvoker {

        /**
         * Calls the method on {@code target}.
         *
         * @throws Exception what the method throws, as it is
         */
        @SuppressWarnings("java:S112") // CDI spec: what the target throws propagates as is
        Object invoke(Object target, Object[] args) throws Exception;
    }
}

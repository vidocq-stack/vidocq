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
package io.vidocq.huygens.core.internal;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * The documented fallback dispatch (PLAN.md, decision of 2026-12-25): when the
 * Class-File API generation cannot run on a stack, the factory falls back to a JDK
 * dynamic proxy whose handler has the exact same semantics — the context captured at
 * creation is applied around every interface method invocation and restored after,
 * exceptions included. {@code Object} methods (toString, equals, hashCode) delegate
 * to the instance without context, like the generated class.
 */
final class ContextualInvocationHandler implements InvocationHandler, ContextualProxy {

    private final Object delegate;
    private final ContextCapture.CapturedContext captured;
    private final Map<String, String> props;

    ContextualInvocationHandler(Object delegate, ContextCapture.CapturedContext captured, Map<String, String> props) {
        this.delegate = delegate;
        this.captured = captured;
        this.props = props;
    }

    @Override
    public Map<String, String> executionProperties() {
        return props;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            // toString, equals, hashCode: delegate to the instance, without context.
            return switch (method.getName()) {
                case "toString" -> delegate.toString();
                case "hashCode" -> delegate.hashCode();
                case "equals" -> delegate.equals(args[0]);
                default -> method.invoke(delegate, args);
            };
        }
        var restorer = captured.begin();
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        } finally {
            restorer.endContext();
        }
    }
}

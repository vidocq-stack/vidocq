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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.microprofile.heisenberg.internal.subpackage.FallbackVisibilityParent;
import java.io.IOException;
import java.lang.reflect.Method;
import org.eclipse.microprofile.faulttolerance.ExecutionContext;
import org.eclipse.microprofile.faulttolerance.Fallback;
import org.eclipse.microprofile.faulttolerance.FallbackHandler;
import org.eclipse.microprofile.faulttolerance.exceptions.FaultToleranceDefinitionException;
import org.junit.jupiter.api.Test;

class FallbackResolverTest {

    private final FallbackResolver resolver = new FallbackResolver();

    @Test
    void resolvesFallbackHandler() throws Exception {
        // MP FT 4.1 §6: fallback via FallbackHandler.handle(ExecutionContext).
        HandlerService service = new HandlerService();
        Method guardedMethod = HandlerService.class.getDeclaredMethod("guarded", String.class);
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object result = resolver.resolve(
                fallback,
                service,
                guardedMethod,
                new Object[]{"alpha"},
                new IOException("backend")
        );

        assertEquals("handler:alpha:backend", result);
    }

    @Test
    void resolvesFallbackMethodUsingMethodHandle() throws Exception {
        MethodService service = new MethodService();
        Method guardedMethod = MethodService.class.getDeclaredMethod("guarded", String.class);
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object result = resolver.resolve(
                fallback,
                service,
                guardedMethod,
                new Object[]{"beta"},
                new IOException("backend")
        );

        assertEquals("method:beta", result);
    }

    @Test
    void rejectsIncompatibleFallbackMethodReturnType() throws Exception {
        Method guardedMethod = InvalidMethodService.class.getDeclaredMethod("guarded");
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        FaultToleranceDefinitionException error = assertThrows(
                FaultToleranceDefinitionException.class,
                () -> resolver.validateDefinition(InvalidMethodService.class, guardedMethod, fallback)
        );

        assertTrue(error.getMessage().contains("Invalid fallbackMethod"));
    }

    @Test
    void rejectsMissingFallbackMethod() throws Exception {
        MissingMethodService service = new MissingMethodService();
        Method guardedMethod = MissingMethodService.class.getDeclaredMethod("guarded");
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object[] noParameters = new Object[0];
        IOException failure = new IOException("fail");

        assertThrows(
                FaultToleranceDefinitionException.class,
                () -> resolver.resolve(fallback, service, guardedMethod, noParameters, failure)
        );
    }

    @Test
    void resolvesFallbackMethodFromInterfaceDefaultMethod() throws Exception {
        DefaultFallbackService service = new DefaultFallbackService();
        Method guardedMethod = DefaultFallbackService.class.getDeclaredMethod("guarded", String.class);
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object result = resolver.resolve(
                fallback,
                service,
                guardedMethod,
                new Object[]{"gamma"},
                new IOException("backend")
        );

        assertEquals("default:gamma", result);
    }

    @Test
    void rejectsFallbackMethodFromSuperclassPrivateMethod() throws Exception {
        PrivateSuperclassService service = new PrivateSuperclassService();
        Method guardedMethod = PrivateSuperclassService.class.getDeclaredMethod("guarded", String.class);
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object[] parameters = {"delta"};
        IOException failure = new IOException("fail");

        assertThrows(
                FaultToleranceDefinitionException.class,
                () -> resolver.resolve(fallback, service, guardedMethod, parameters, failure)
        );
    }

    @Test
    void rejectsFallbackMethodWhenOnlyPackagePrivateInDifferentPackage() throws Exception {
        OutOfPackageService service = new OutOfPackageService();
        Method guardedMethod = OutOfPackageService.class.getDeclaredMethod("guarded", String.class);
        Fallback fallback = guardedMethod.getAnnotation(Fallback.class);

        Object[] parameters = {"epsilon"};
        IOException failure = new IOException("fail");

        assertThrows(
                FaultToleranceDefinitionException.class,
                () -> resolver.resolve(fallback, service, guardedMethod, parameters, failure)
        );
    }

    static class HandlerService {
        @Fallback(Handler.class)
        String guarded(String value) {
            return "unreachable";
        }
    }

    public static class Handler implements FallbackHandler<String> {
        @Override
        public String handle(ExecutionContext context) {
            return "handler:"
                    + context.getParameters()[0]
                    + ":"
                    + context.getFailure().getMessage();
        }
    }

    static class MethodService {
        @Fallback(fallbackMethod = "recover")
        String guarded(String value) {
            return "unreachable";
        }

        @SuppressWarnings("UnusedMethod") // named by @Fallback(fallbackMethod), called by reflection
        private String recover(String value) {
            return "method:" + value;
        }
    }

    static class InvalidMethodService {
        @Fallback(fallbackMethod = "recover")
        String guarded() {
            return "unreachable";
        }

        int recover() {
            return 42;
        }
    }

    static class MissingMethodService {
        @Fallback(fallbackMethod = "recover")
        String guarded() {
            return "unreachable";
        }
    }

    interface DefaultFallbackContract {
        default String fallback(String value) {
            return "default:" + value;
        }
    }

    static class DefaultFallbackService implements DefaultFallbackContract {
        @Fallback(fallbackMethod = "fallback")
        String guarded(String value) {
            return "unreachable";
        }
    }

    static class PrivateFallbackParent {
        @SuppressWarnings("unused")
        private String fallback(String value) {
            return "private:" + value;
        }
    }

    static class PrivateSuperclassService extends PrivateFallbackParent {
        @Fallback(fallbackMethod = "fallback")
        String guarded(String value) {
            return "unreachable";
        }
    }

    static class OutOfPackageService extends FallbackVisibilityParent {
        @Fallback(fallbackMethod = "fallback")
        String guarded(String value) {
            return "unreachable";
        }
    }
}


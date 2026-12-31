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
package io.vidocq.jakartaee.vauban.core.extensions;

import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import jakarta.enterprise.inject.build.compatible.spi.BeanInfo;
import jakarta.enterprise.inject.build.compatible.spi.InterceptorInfo;
import jakarta.enterprise.inject.build.compatible.spi.InvokerFactory;
import jakarta.enterprise.inject.build.compatible.spi.Messages;
import jakarta.enterprise.inject.build.compatible.spi.ObserverInfo;
import jakarta.enterprise.inject.build.compatible.spi.Registration;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.getDeclaredMethodsSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.makeAccessibleSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.phaseError;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.unwrapped;

/**
 * The {@code @Registration} phase of the build compatible extensions, CDI 4.1 chapter 28: the beans, observers and
 * interceptors each method is called for, and the invokers it builds.
 */
final class BceRegistrationPhase {

    private BceRegistrationPhase() {
        // Static phase, nothing to instantiate.
    }

    /**
     * What the {@code @Registration} phase reads besides its targets: the classes as {@code @Enhancement} left them,
     * the class loader, the types, and the annotations the configs of a class left on the parameters of the methods it
     * inherits, which its invokers' lookups read (BUG-20261118-55).
     */
    record RegistrationContext(IndexLookup lookup, ClassLoader classLoader, VaubanTypes types,
                                       EnhancedClasses.InheritedParameters inherited) {
    }

    /**
     * Process @Registration methods — main phase for Invokers.
     */
    @SuppressWarnings({"java:S3011", "java:S135", "java:S107"}) // CDI spec requires reflective access; BCE processing requires multiple contextual parameters
    static void run(Object bce, Class<?> bceClass,
                    List<BeanDescriptor> beans,
                    List<io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor> observers,
                    List<InterceptorBean> interceptors,
                    RegistrationContext context,
                    PhaseFailures failures,
                    List<VaubanInvokerFactory> invokers) {
        var lookup = context.lookup();
        var classLoader = context.classLoader();
        var types = context.types();
        for (var method : getDeclaredMethodsSafe(bceClass)) {
            var registration = method.getAnnotation(Registration.class);
            if (registration == null) continue;

            makeAccessibleSafe(method);

            if (hasObserverInfoParam(method)) {
                for (var observer : observers) {
                    if (!BceTypeMatcher.matchesObserverTypes(registration.types(), observer, lookup, classLoader)) {
                        continue;
                    }
                    var observerInfo = new VaubanBceObserverInfo(observer, declaringBean(observer, beans), lookup);
                    invokeRegistrationMethodWithObserver(method, bce, observerInfo, types, failures);
                }
                continue;
            }

            for (var target : registrationTargets(method, registration.types(), beans, interceptors, lookup,
                    classLoader)) {
                invokers.add(invokeRegistrationMethod(method, bce, target, context, failures));
            }
        }
    }

    /**
     * What a {@code @Registration} method with a {@code BeanInfo} or an {@code InterceptorInfo} parameter is called
     * for, in order: the beans whose bean types hold an expected type, the built-in beans that do
     * ({@link BuiltInBeans}), then the interceptors whose bean types do, and nothing else, as CDI 4.1 says. When no
     * bean had an expected type, the container gave the classes of the archive that had one, beans or not, and the
     * processor nothing (BUG-20261117-06). An {@code InterceptorInfo} parameter takes the interceptors only, as
     * CDI 4.1 says: handed a bean, it failed the deployment with "argument type mismatch" (BUG-20261117-02).
     */
    private static List<BeanInfo> registrationTargets(Method method, Class<?>[] expected, List<BeanDescriptor> beans,
            List<InterceptorBean> interceptors, IndexLookup lookup, ClassLoader classLoader) {
        var interceptorsOnly = hasInterceptorInfoParam(method);
        var interceptorClasses = interceptors.stream()
                .map(interceptor -> interceptor.interceptor().interceptorClass())
                .collect(Collectors.toSet());
        var targets = new ArrayList<BeanInfo>();
        if (!interceptorsOnly) {
            for (var bean : beans) {
                // An interceptor is matched below, as an interceptor
                if (!interceptorClasses.contains(bean.beanClass())
                        && BceTypeMatcher.matchesRegistrationTypes(expected, bean)) {
                    targets.add(new VaubanBceBeanInfo(bean, lookup));
                }
            }
            BuiltInBeans.ALL.stream().filter(builtIn -> BceTypeMatcher.matchesRegistrationTypes(expected, builtIn))
                    .forEach(builtIn -> targets.add(VaubanBceBeanInfo.builtIn(builtIn, lookup)));
        }
        for (var interceptor : interceptors) {
            if (BceTypeMatcher.matchesInterceptorTypes(expected, interceptor.interceptor(), lookup, classLoader)) {
                targets.add(new VaubanBceInterceptorInfo(interceptor.interceptor(), interceptor.bean(), lookup));
            }
        }
        return targets;
    }

    /**
     * The managed bean whose class declares {@code observer}, among {@code beans}; {@code null} for none. CDI 4.1 gives
     * an {@code ObserverInfo} that bean, which it had not (BUG-20261117-09).
     */
    private static BeanDescriptor declaringBean(ObserverDescriptor observer, List<BeanDescriptor> beans) {
        if (observer.isSynthetic()) {
            return null;
        }
        return beans.stream()
                .filter(bean -> bean.kind() == BeanDescriptor.BeanKind.MANAGED
                        && bean.beanClass().equals(observer.declaringClass()))
                .findFirst().orElse(null);
    }

    /** An interceptor, and its class as the managed bean it would be, or {@code null} when it cannot be one. */
    record InterceptorBean(InterceptorDescriptor interceptor, BeanDescriptor bean) {
    }

    /**
     * Each interceptor with its class described as a managed bean: CDI 4.1 gives an interceptor's {@code BeanInfo} the
     * bean types, qualifiers and injection points of its class, which it had none of (BUG-20261117-04).
     */
    static List<InterceptorBean> interceptorsAsBeans(List<InterceptorDescriptor> interceptors,
            java.util.function.Function<DotName, BeanDescriptor> managedBean) {
        return interceptors.stream()
                .map(interceptor -> new InterceptorBean(interceptor, managedBean.apply(interceptor.interceptorClass())))
                .toList();
    }

    private static boolean hasObserverInfoParam(Method method) {
        for (var param : method.getParameters()) {
            if (ObserverInfo.class.isAssignableFrom(param.getType())) return true;
        }
        return false;
    }

    /** Whether the method takes an {@code InterceptorInfo}: CDI 4.1 calls it for the interceptors, and no other bean. */
    private static boolean hasInterceptorInfoParam(Method method) {
        for (var param : method.getParameterTypes()) {
            if (InterceptorInfo.class.isAssignableFrom(param)) return true;
        }
        return false;
    }

    private static void invokeRegistrationMethodWithObserver(Method method, Object bce,
                                                              VaubanBceObserverInfo observerInfo,
                                                              VaubanTypes types, PhaseFailures failures) {
        var messages = new VaubanMessages();
        var params = method.getParameters();
        var args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            var paramType = params[i].getType();
            if (ObserverInfo.class.isAssignableFrom(paramType)) {
                args[i] = observerInfo;
            } else if (Messages.class.isAssignableFrom(paramType)) {
                args[i] = messages;
            } else if (jakarta.enterprise.inject.build.compatible.spi.Types.class.isAssignableFrom(paramType)) {
                args[i] = types;
            }
        }

        try {
            method.invoke(bce, args);
        } catch (Exception e) {
            failures.thrown(registrationError(method, e), unwrapped(e));
        }
        failures.reported(messages);
    }

    /** Calls the {@code @Registration} {@code method} for {@code beanInfo}; returns the invokers it built. */
    private static VaubanInvokerFactory invokeRegistrationMethod(Method method, Object bce, BeanInfo beanInfo,
                                                                 RegistrationContext context,
                                                                 PhaseFailures failures) {
        var classLoader = context.classLoader();
        var types = context.types();
        var invokerFactory = new VaubanInvokerFactory(classLoader, context.inherited());
        var messages = new VaubanMessages();
        var args = resolveRegistrationArgs(method, beanInfo, invokerFactory, messages, types);

        try {
            method.invoke(bce, args);
        } catch (Exception e) {
            failures.thrown(registrationError(method, e), unwrapped(e));
        }
        failures.reported(messages);
        return invokerFactory;
    }

    private static Object[] resolveRegistrationArgs(Method method, BeanInfo beanInfo,
                                                    VaubanInvokerFactory invokerFactory,
                                                    VaubanMessages messages, VaubanTypes types) {
        var params = method.getParameters();
        var args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            var paramType = params[i].getType();
            if (BeanInfo.class.isAssignableFrom(paramType)) {
                args[i] = beanInfo;
            } else if (InvokerFactory.class.isAssignableFrom(paramType)) {
                args[i] = invokerFactory;
            } else if (Messages.class.isAssignableFrom(paramType)) {
                args[i] = messages;
            } else if (jakarta.enterprise.inject.build.compatible.spi.Types.class.isAssignableFrom(paramType)) {
                args[i] = types;
            }
        }
        return args;
    }

    /**
     * The line a {@code @Registration} method's failure adds: a {@code DeploymentException} it throws, the invoker
     * factory's own (BUG-20261117-06), or an {@code IllegalStateException}, reads as its message alone; any other
     * failure as {@link ExtensionReflection#phaseError} writes it.
     */
    private static String registrationError(Method method, Exception e) {
        var thrown = unwrapped(e);
        return e instanceof java.lang.reflect.InvocationTargetException && thrown.getMessage() != null
                && (thrown instanceof IllegalStateException
                        || thrown instanceof jakarta.enterprise.inject.spi.DeploymentException)
                ? thrown.getMessage() : phaseError("@Registration", method, thrown);
    }
}

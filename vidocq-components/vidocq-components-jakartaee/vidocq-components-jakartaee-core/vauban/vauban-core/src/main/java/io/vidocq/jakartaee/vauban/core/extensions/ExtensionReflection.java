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

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.ServiceConfigurationError;

/**
 * What the phases of the build compatible extensions share about an extension class: its instance, its methods in the
 * order they run, and the line a failure of a method adds to the errors of its phase.
 */
final class ExtensionReflection {

    private ExtensionReflection() {
        // Static phase, nothing to instantiate.
    }

    static void makeAccessibleSafe(java.lang.reflect.AccessibleObject member) {
        member.trySetAccessible();
    }

    @SuppressWarnings("java:S3011") // CDI spec requires reflective access
    static Object instantiateBce(Class<?> bceClass) throws ReflectiveOperationException {
        // Prefer ServiceLoader: a BCE declared via `provides ... with` is instantiated by the
        // module system WITHOUT requiring the module to open its package to vauban-core. This
        // removes the deep reflection that forced `opens <pkg> to io.vidocq.jakartaee.vauban.core`.
        var loaded = serviceLoaderInstance(bceClass);
        if (loaded != null) return loaded;

        // Fallback: class path, unnamed module, or a BCE not declared as a service.
        var ctor = bceClass.getDeclaredConstructor();
        makeAccessibleSafe(ctor);
        return ctor.newInstance();
    }

    /**
     * Returns the {@link java.util.ServiceLoader}-provided instance for {@code bceClass} if it
     * is registered as a {@code BuildCompatibleExtension} service on its own class loader,
     * otherwise {@code null}. The module system performs the instantiation, so no qualified
     * {@code opens} to vauban-core is needed on the module path.
     */
    private static Object serviceLoaderInstance(Class<?> bceClass) {
        try {
            var loader = java.util.ServiceLoader.load(
                    jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension.class,
                    bceClass.getClassLoader());
            for (var provider : loader.stream().toList()) {
                if (provider.type().equals(bceClass)) {
                    return provider.get();
                }
            }
        } catch (RuntimeException | ServiceConfigurationError | LinkageError _) {
            // ServiceLoader unavailable / misconfigured — fall back to reflection.
        }
        return null;
    }

    /** What an extension method threw: the cause of the {@code InvocationTargetException} of a reflective call. */
    static Throwable unwrapped(Exception e) {
        return e instanceof java.lang.reflect.InvocationTargetException ite
                ? java.util.Objects.requireNonNullElse(ite.getCause(), ite) : e;
    }

    /**
     * The line an extension method's failure adds to the errors of its phase: {@code <phase> error: <message>}, or,
     * for a failure without a message, such as the {@code AssertionError} of a failed {@code assert}, the extension
     * class, the method and the failure's type, where the line read {@code null} (BUG-20261117-46).
     */
    static String phaseError(String phase, Method method, Throwable thrown) {
        var message = thrown.getMessage();
        return message != null ? phase + " error: " + message
                : phase + " error in " + method.getDeclaringClass().getName() + "." + method.getName() + ": "
                        + thrown.getClass().getName();
    }

    /**
     * Get declared methods including from superclasses (for InvokerHolderExtensionBase pattern),
     * sorted by @Priority (lower value = earlier execution, no @Priority = APPLICATION + 500 = 2500).
     *
     * <p>Defensive: {@code Class.getDeclaredMethods()} triggers resolution of the
     * signature types (parameters, return, throws). If a signature references a
     * type absent from the classpath (typically an optional dependency of the
     * scanned module — e.g. {@code jakarta.xml.bind.JAXBException} in a
     * {@code throws} clause of {@code cassini-core/MessageBodyRegistry}), the JVM
     * throws a {@link LinkageError} (typically {@code NoClassDefFoundError}).
     * We catch it and skip this layer of the hierarchy — the class simply cannot
     * be inspected method-by-method in this context.</p>
     */
    static Method[] getDeclaredMethodsSafe(Class<?> cls) {
        var methods = new ArrayList<Method>();
        for (var c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Collections.addAll(methods, c.getDeclaredMethods());
            } catch (LinkageError _) {
                // Optional type missing in a signature — skip this layer.
            }
        }
        methods.sort(Comparator.comparingInt(ExtensionReflection::getMethodPriority));
        return methods.toArray(new Method[0]);
    }

    private static final int DEFAULT_PRIORITY = 2500; // APPLICATION(2000) + 500

    private static int getMethodPriority(Method m) {
        var p = m.getAnnotation(jakarta.annotation.Priority.class);
        return p != null ? p.value() : DEFAULT_PRIORITY;
    }
}

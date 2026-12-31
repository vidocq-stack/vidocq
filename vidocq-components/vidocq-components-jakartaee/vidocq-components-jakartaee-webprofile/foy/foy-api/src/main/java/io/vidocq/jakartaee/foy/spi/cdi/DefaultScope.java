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
package io.vidocq.jakartaee.foy.spi.cdi;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ConversationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.inject.Model;
import jakarta.enterprise.inject.Stereotype;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.inject.Scope;
import jakarta.inject.Singleton;

import java.util.List;
import java.util.Set;

/**
 * The scope Foy's build compatible extensions give a component class (a servlet, a WebSocket endpoint) that has none,
 * so that CDI injects it: {@code @Dependent}, since Foy decides how many instances there are.
 */
public final class DefaultScope {

    /** Built-in scopes, pseudo-scopes and the {@code @Model} stereotype, matched by name before the model is asked. */
    private static final Set<String> BUILT_IN_BEAN_DEFINING = Set.of(
            Dependent.class.getName(), ApplicationScoped.class.getName(), RequestScoped.class.getName(),
            SessionScoped.class.getName(), ConversationScoped.class.getName(), Singleton.class.getName(),
            Model.class.getName());

    /**
     * Packages whose annotation types are never scopes or stereotypes (the built-in scopes are
     * matched first, by name), so an unresolvable declaration there does not block {@code @Dependent}.
     */
    private static final List<String> KNOWN_API_PACKAGES = List.of(
            "java.", "javax.", "jdk.", "jakarta.servlet.", "jakarta.websocket.", "jakarta.annotation.",
            "jakarta.inject.", "jakarta.security.",
            "jakarta.enterprise.", "jakarta.interceptor.", "jakarta.decorator.");

    private DefaultScope() {
    }

    /** Makes the class {@code @Dependent}, unless it has a scope or a stereotype, or may have one. */
    public static void dependent(ClassConfig type) {
        if (!hasBeanDefiningAnnotation(type.info())) {
            type.addAnnotation(Dependent.class);
        }
    }

    /**
     * Whether {@code cls} already has a scope or a stereotype, or may have one: an annotation type
     * the model cannot resolve (a library stereotype or scope, say) counts as bean-defining, so the
     * class is left alone rather than given a second scope. Annotation types of the JDK, the Servlet
     * and WebSocket APIs and the CDI / injection APIs are known not to be scopes or stereotypes unless listed in
     * {@link #BUILT_IN_BEAN_DEFINING} or meta-annotated as such.
     */
    private static boolean hasBeanDefiningAnnotation(ClassInfo cls) {
        for (AnnotationInfo annotation : cls.annotations()) {
            String name = annotation.name();
            if (BUILT_IN_BEAN_DEFINING.contains(name)) return true;
            ClassInfo declaration;
            try {
                declaration = annotation.declaration();
            } catch (IllegalArgumentException _) {
                // vauban's model throws for an annotation type it has not indexed.
                if (isKnownApiAnnotation(name)) continue;
                return true;
            }
            if (declaration.hasAnnotation(NormalScope.class)
                    || declaration.hasAnnotation(Scope.class)
                    || declaration.hasAnnotation(Stereotype.class)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isKnownApiAnnotation(String annotationName) {
        for (String prefix : KNOWN_API_PACKAGES) {
            if (annotationName.startsWith(prefix)) return true;
        }
        return false;
    }
}

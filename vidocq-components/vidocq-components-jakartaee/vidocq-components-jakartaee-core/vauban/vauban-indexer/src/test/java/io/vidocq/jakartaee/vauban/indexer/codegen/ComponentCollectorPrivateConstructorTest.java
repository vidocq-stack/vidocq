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
package io.vidocq.jakartaee.vauban.indexer.codegen;

import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;
import io.vidocq.jakartaee.vauban.indexer.model.ClassInfo;
import io.vidocq.jakartaee.vauban.indexer.model.ClassInfo.ClassKind;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.MethodInfo;
import io.vidocq.jakartaee.vauban.indexer.model.ParameterInfo;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ComponentCollector#usesPrivateConstructor} says which beans the container builds through a private
 * constructor, the ones {@code -Avauban.privateConstructors} reports (vauban#694): the constructor it picks is the one
 * {@link ComponentCollector#instantiableCtorParams} refuses for being private.
 */
@DisplayName("ComponentCollector — which beans are built through a private constructor")
class ComponentCollectorPrivateConstructorTest {

    private static final int PUBLIC = 0x0001;
    private static final int PRIVATE = 0x0002;
    private static final int ABSTRACT = 0x0400;
    private static final TypeInfo VOID = new TypeInfo.VoidType();
    private static final TypeInfo STRING = new TypeInfo.ClassType(DotName.of("java.lang.String"));
    private static final TypeInfo INT = new TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind.INT);

    private static MethodInfo constructor(int flags, boolean injected, TypeInfo... parameters) {
        var typed = java.util.Arrays.stream(parameters)
                .map(type -> new ParameterInfo("p", type, List.of())).toList();
        var annotations = injected
                ? List.of(new AnnotationInfo(DotName.of("jakarta.inject.Inject"), Map.of())) : List.<AnnotationInfo>of();
        return new MethodInfo("<init>", VOID, typed, List.of(), flags, annotations);
    }

    private static ClassInfo bean(int classFlags, MethodInfo... constructors) {
        return new ClassInfo(DotName.of("app.Bean"), DotName.of("java.lang.Object"), List.of(), classFlags,
                List.of(), List.of(constructors), List.of(), ClassKind.CLASS);
    }

    @Test
    @DisplayName("a private no-arg constructor is reported")
    void privateNoArg() {
        var bean = bean(PUBLIC, constructor(PRIVATE, false));

        assertTrue(ComponentCollector.usesPrivateConstructor(bean));
        assertTrue(ComponentCollector.instantiableCtorParams(bean).isEmpty());
    }

    @Test
    @DisplayName("a private @Inject constructor is reported")
    void privateInject() {
        assertTrue(ComponentCollector.usesPrivateConstructor(bean(PUBLIC, constructor(PRIVATE, true, STRING))));
    }

    @Test
    @DisplayName("a private no-arg constructor beside a non-private @Inject one is not")
    void injectedWinsOverPrivateNoArg() {
        var bean = bean(PUBLIC, constructor(PRIVATE, false), constructor(0, true, STRING));

        assertFalse(ComponentCollector.usesPrivateConstructor(bean));
        assertEquals(List.of("java.lang.String"), ComponentCollector.instantiableCtorParams(bean).orElseThrow());
    }

    @Test
    @DisplayName("a private @Inject constructor beside a non-private no-arg one is")
    void privateInjectedWinsOverNoArg() {
        assertTrue(ComponentCollector.usesPrivateConstructor(
                bean(PUBLIC, constructor(PUBLIC, false), constructor(PRIVATE, true, STRING))));
    }

    @Test
    @DisplayName("a non-private no-arg constructor beside a private one with parameters is not")
    void nonPrivateNoArg() {
        assertFalse(ComponentCollector.usesPrivateConstructor(
                bean(PUBLIC, constructor(PRIVATE, false, STRING), constructor(0, false))));
    }

    @Test
    @DisplayName("a private no-arg constructor beside a private one with parameters is reported")
    void privateNoArgBesideOther() {
        assertTrue(ComponentCollector.usesPrivateConstructor(
                bean(PUBLIC, constructor(PRIVATE, false), constructor(PRIVATE, false, STRING))));
    }

    @Test
    @DisplayName("a non-private constructor, an implicit one or an abstract class is not")
    void notReported() {
        assertFalse(ComponentCollector.usesPrivateConstructor(bean(PUBLIC, constructor(0, false))));
        assertFalse(ComponentCollector.usesPrivateConstructor(bean(PUBLIC)));
        assertFalse(ComponentCollector.usesPrivateConstructor(bean(PUBLIC | ABSTRACT, constructor(PRIVATE, false))));
    }

    @Test
    @DisplayName("the (ProxyLink) entry constructor is no candidate")
    void proxyLinkConstructorIsIgnored() {
        var link = new TypeInfo.ClassType(DotName.of("io.vidocq.jakartaee.vauban.api.ProxyLink"));

        assertFalse(ComponentCollector.usesPrivateConstructor(
                bean(PUBLIC, constructor(PRIVATE, false, link), constructor(0, false))));
        assertTrue(ComponentCollector.usesPrivateConstructor(
                bean(PUBLIC, constructor(PRIVATE, false, link), constructor(PRIVATE, false))));
    }

    @Test
    @DisplayName("a private constructor with a parameter that cannot be named stays reported, a non-private one is not")
    void unnameableParameter() {
        assertFalse(ComponentCollector.usesPrivateConstructor(bean(PUBLIC, constructor(0, true, INT))));
        assertTrue(ComponentCollector.usesPrivateConstructor(bean(PUBLIC, constructor(PRIVATE, true, INT))));
    }
}

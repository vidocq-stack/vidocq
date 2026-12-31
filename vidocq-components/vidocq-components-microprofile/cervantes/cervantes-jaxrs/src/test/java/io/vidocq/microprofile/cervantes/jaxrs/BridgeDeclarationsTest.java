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
package io.vidocq.microprofile.cervantes.jaxrs;

import io.vidocq.microprofile.cervantes.jaxrs.RolesAllowedDynamicFeature.Constraint;
import io.vidocq.microprofile.cervantes.jaxrs.RolesAllowedDynamicFeature.Kind;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The declarations read from the class file of a supertype that cannot list its declared methods keep their
 * constraint when the typed override is reached through its erased declaration, and when a type variable is handed on
 * to the supertype. The fixtures are loaded where {@link BrgMissing} is missing ({@link BridgeFixtures}).
 */
class BridgeDeclarationsTest {

    /** The resource method is the erased generic declaration; the override is only reached through its bridge. */
    @Test
    void aTypedOverride_isReachedFromTheErasedDeclaration() throws Exception {
        ClassLoader loader = BridgeFixtures.loader(true);
        Class<?> api = Class.forName(BrgApi.class.getName(), true, loader);
        Class<?> resource = UnlinkableHierarchy.load(loader, BrgDenyingRes.class);

        assertEquals(Kind.DENY_ALL, RolesAllowedDynamicFeature
                .effectiveConstraint(resource, api.getMethod("create", Object.class)).kind());
    }

    @Test
    void theClassLevelAnnotationOfATypedOverride_isReachedFromTheErasedDeclaration() throws Exception {
        ClassLoader loader = BridgeFixtures.loader(true);
        Class<?> api = Class.forName(BrgApi.class.getName(), true, loader);
        Class<?> resource = UnlinkableHierarchy.load(loader, BrgClassLevelRes.class);

        Constraint constraint = RolesAllowedDynamicFeature
                .effectiveConstraint(resource, api.getMethod("create", Object.class));
        assertEquals(Kind.ROLES_ALLOWED, constraint.kind());
        assertEquals(List.of(Set.of("staff")), constraint.roleSets());
    }

    /** The bound of a type variable of the resource class is the erasure of the argument it hands on. */
    @Test
    void aBoundedTypeVariableHandedOn_takesTheErasureOfItsBound() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgBoundedRes.class, Number.class).kind());
    }

    /**
     * The resource method is the bridge {@code create(Object)}: the declaration of the supertype has the same erased
     * descriptor, so it is overridden at the JVM level, as the reflection path decides.
     */
    @Test
    void theBridgeOfABoundedOverride_reachesTheDeclarationItOverridesAtTheJvmLevel() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgBoundedRes.class, Object.class).kind());
    }

    @Test
    void theBridgeOfATypedOverride_reachesTheDeclarationOfTheGenericSupertype() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgStringRes.class, Object.class).kind());
        assertEquals(Kind.DENY_ALL, constraintOf(BrgStringRes.class, String.class).kind());
    }

    /** A compiler that leaves the bridge without annotations: the method it calls is read. */
    @Test
    void aBridgeWithoutAnnotations_takesTheOnesOfTheMethodItCalls() throws Exception {
        ClassLoader loader = BridgeFixtures.loaderWithoutBridgeAnnotations();
        Class<?> api = Class.forName(BrgApi.class.getName(), true, loader);
        Class<?> resource = UnlinkableHierarchy.load(loader, BrgDenyingRes.class);

        assertEquals(Kind.DENY_ALL, RolesAllowedDynamicFeature
                .effectiveConstraint(resource, api.getMethod("create", Object.class)).kind());
    }

    @Test
    void aBridgeWithoutAnnotations_keepsTheClassLevelAnnotationOfItsClass() throws Exception {
        ClassLoader loader = BridgeFixtures.loaderWithoutBridgeAnnotations();
        Class<?> api = Class.forName(BrgApi.class.getName(), true, loader);
        Class<?> resource = UnlinkableHierarchy.load(loader, BrgClassLevelRes.class);

        Constraint constraint = RolesAllowedDynamicFeature
                .effectiveConstraint(resource, api.getMethod("create", Object.class));
        assertEquals(Kind.ROLES_ALLOWED, constraint.kind());
        assertEquals(List.of(Set.of("staff")), constraint.roleSets());
    }

    @Test
    void anArrayOfABoundedTypeVariable_takesTheErasureOfItsBound() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgArrayRes.class, Number[].class).kind());
    }

    @Test
    void anIntersectionBound_takesTheErasureOfItsFirstBound() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgIntersectionRes.class, Runnable.class).kind());
    }

    /** The variable is declared by the enclosing class: its erasure is unknown, the declaration may be overridden. */
    @Test
    void aTypeVariableOfAnEnclosingClass_isNotTakenForObject() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgOuter.Inner.class, Number.class).kind());
    }

    /**
     * {@code X extends T}, {@code T} declared by the enclosing class: the erasure of the bound is unknown, not
     * {@code Object}, so the declaration (erased to {@code Number} by javac) may be overridden.
     */
    @Test
    void aTypeVariableBoundedByOneOfTheEnclosingClass_isNotTakenForObject() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgBoundedOuter.Inner.class, Number.class).kind());
    }

    /** The bridge and the method it calls both apply: their role sets are both required. */
    @Test
    void theRolesOfTheBridgeAndOfItsTarget_bothApply() throws Exception {
        ClassLoader loader = BridgeFixtures.loaderWithBridgeRole();
        Class<?> api = Class.forName(BrgApi.class.getName(), true, loader);
        Class<?> resource = UnlinkableHierarchy.load(loader, BrgRolesRes.class);

        Constraint constraint = RolesAllowedDynamicFeature
                .effectiveConstraint(resource, api.getMethod("create", Object.class));
        assertEquals(Kind.ROLES_ALLOWED, constraint.kind());
        assertEquals(List.of(Set.of("bridge"), Set.of("target")), constraint.roleSets());
    }

    @Test
    void anUnboundedTypeVariableHandedOn_takesObject() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgUnboundedRes.class, Object.class).kind());
    }

    @Test
    void aTypeVariableBoundedByAnother_takesTheErasureOfTheFirstBoundOfEach() throws Exception {
        assertEquals(Kind.DENY_ALL, constraintOf(BrgChainedRes.class, CharSequence.class).kind());
    }

    /** A raw extension gives the supertype no argument: its declaration is overloaded, not overridden. */
    @Test
    void aRawExtension_doesNotReachAnOverload() throws Exception {
        assertEquals(Kind.NONE, constraintOf(BrgRawRes.class, Number.class).kind());
    }

    private static Constraint constraintOf(Class<?> fixture, Class<?> parameter) throws Exception {
        Class<?> resource = UnlinkableHierarchy.load(BridgeFixtures.loader(true), fixture);
        Method method;
        try {
            method = resource.getMethod("create", parameter);
        } catch (NoSuchMethodException _) {
            return Constraint.NONE;
        }
        return RolesAllowedDynamicFeature.effectiveConstraint(resource, method);
    }
}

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

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A generic signature that names a class absent at run time (BUG-20261211-46): the annotation of a generic declaration
 * still applies to the method that overrides it, and never to an overload. The fixtures are top-level classes, loaded
 * where {@link SigMissing} is missing ({@link SignatureFixtures}).
 */
class UnreadableGenericSignaturesTest {

    @Test
    void aParameterNamingAMissingClass_reachesItsOverrideOnly() throws Exception {
        assertRoles(constraintOf(SigRes1.class, "find", Collection.class));
        assertNone(constraintOf(SigRes1.class, "find", List.class));
        assertNone(constraintOf(SigRes1.class, "find", Set.class));
    }

    @Test
    void anUnreadableInterface_keepsTheTypeArgumentsOfTheSuperclass() throws Exception {
        assertRoles(constraintOf(SigRes2.class, "find", String.class));
        assertNone(constraintOf(SigRes2.class, "find", Integer.class));
    }

    @Test
    void anUnreadableInterface_keepsTheTypeArgumentsOfTheOtherInterfaces() throws Exception {
        assertRoles(constraintOf(SigRes7.class, "find", String.class));
        assertNone(constraintOf(SigRes7.class, "find", Integer.class));
    }

    /** No method that loaded takes a class absent at run time. */
    @Test
    void aTypeArgumentOfAMissingClass_takesNoParameter() throws Exception {
        assertNone(constraintOf(SigRes4.class, "find", Integer.class));
    }

    @Test
    void aParameterizedTypeArgumentNamingAMissingClass_takesItsErasureOnly() throws Exception {
        assertRoles(constraintOf(SigRes6.class, "find", List.class));
        assertNone(constraintOf(SigRes6.class, "find", Set.class));
    }

    @Test
    void aTypeArgumentHandedOnThroughATypeParameter_isFollowed() throws Exception {
        assertRoles(constraintOf(SigRes8.class, "find", String.class));
        assertNone(constraintOf(SigRes8.class, "find", Integer.class));
    }

    /** A supertype whose declared methods cannot all be linked is read from its class file, with the same rule. */
    @Test
    void anUnlinkableGenericSuperclass_reachesItsOverrideOnly() throws Exception {
        assertRoles(constraintOf(SigGenRes.class, "find", String.class));
        assertNone(constraintOf(SigGenRes.class, "find", Integer.class));
    }

    @Test
    void anArrayOfATypeParameter_takesTheArrayOfItsArgumentOnly() throws Exception {
        assertRoles(constraintOf(SigRes9.class, "find", String[].class));
        assertNone(constraintOf(SigRes9.class, "find", Integer[].class));
        assertRoles(constraintOf(SigGenArrayRes.class, "find", String[].class));
        assertNone(constraintOf(SigGenArrayRes.class, "find", Integer[].class));
    }

    /** A type parameter without an argument has the erasure of its bound: the method of that erasure overrides. */
    @Test
    void aBoundedTypeParameterWithoutArgument_takesTheErasureOfItsBound() throws Exception {
        assertRoles(constraintOf(SigRes10.class, "find", CharSequence.class));
        assertNone(constraintOf(SigRes10.class, "find", String.class));
    }

    /** Without class files, what the unreadable signatures say is unknown: the overrides keep their constraint. */
    @Test
    void withoutClassFiles_theOverridesKeepTheirConstraint() throws Exception {
        ClassLoader loader = SignatureFixtures.loader(false);
        for (Class<?> fixture : List.of(SigRes2.class, SigRes7.class, SigRes8.class)) {
            assertRoles(constraintOf(loader, fixture, "find", String.class));
        }
        assertRoles(constraintOf(loader, SigRes6.class, "find", List.class));
    }

    private static Constraint constraintOf(Class<?> fixture, String name, Class<?> parameter) throws Exception {
        return constraintOf(SignatureFixtures.loader(true), fixture, name, parameter);
    }

    private static Constraint constraintOf(ClassLoader loader, Class<?> fixture, String name, Class<?> parameter)
            throws Exception {
        Class<?> resource = UnlinkableHierarchy.load(loader, fixture);
        return RolesAllowedDynamicFeature.effectiveConstraint(resource, resource.getMethod(name, parameter));
    }

    private static void assertRoles(Constraint constraint) {
        assertEquals(Kind.ROLES_ALLOWED, constraint.kind(), constraint::toString);
        assertEquals(List.of(Set.of("admin")), constraint.roleSets());
    }

    private static void assertNone(Constraint constraint) {
        assertEquals(Kind.NONE, constraint.kind(), constraint::toString);
    }
}

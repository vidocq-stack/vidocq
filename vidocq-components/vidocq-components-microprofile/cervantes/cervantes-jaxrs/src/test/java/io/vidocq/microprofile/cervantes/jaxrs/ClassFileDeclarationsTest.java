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

import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.lang.constant.ClassDesc;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether an erased parameter type, read from a class file, may take the parameter type of a method, decided without
 * loading any class by name (BUG-20261211-46).
 */
class ClassFileDeclarationsTest {

    private static boolean mayTake(Class<?> erased, Class<?> actual) {
        return ClassFileDeclarations.mayTake(desc(erased), actual);
    }

    private static ClassDesc desc(Class<?> type) {
        return ClassDesc.ofDescriptor(type.descriptorString());
    }

    @Test
    void aClassTakesItselfAndItsSubtypes_notItsSupertypesNorItsSiblings() {
        assertTrue(mayTake(Collection.class, List.class));
        assertTrue(mayTake(Collection.class, ArrayList.class));
        assertTrue(mayTake(AbstractList.class, ArrayList.class));
        assertTrue(mayTake(RandomAccess.class, ArrayList.class));
        assertTrue(mayTake(Object.class, List.class));
        assertTrue(mayTake(CharSequence.class, String.class)); // the bound of T extends CharSequence
        assertFalse(mayTake(List.class, Collection.class));
        assertFalse(mayTake(List.class, Set.class));
        assertFalse(mayTake(CharSequence.class, Integer.class));
    }

    @Test
    void aClassMissingAtRunTime_takesNothing() {
        assertFalse(ClassFileDeclarations.mayTake(ClassDesc.of("com.example.absent.Missing"), String.class));
        assertFalse(ClassFileDeclarations.mayTake(ClassDesc.of("com.example.absent.Missing").arrayType(),
                String[].class));
    }

    @Test
    void arraysOfAGenericComponent_followTheirComponents() {
        assertTrue(mayTake(Object[].class, String[].class));
        assertTrue(mayTake(CharSequence[].class, String[].class));
        assertTrue(mayTake(Object[][].class, String[][].class));
        assertTrue(mayTake(Object[].class, String[][].class));
        assertFalse(mayTake(CharSequence[].class, Integer[].class));
        assertFalse(mayTake(String[].class, Object[].class));
        assertFalse(mayTake(Object[][].class, String[].class));
        assertFalse(mayTake(Object[].class, int[].class));
        assertTrue(mayTake(int[].class, int[].class));
        assertFalse(mayTake(long[].class, int[].class));
    }

    @Test
    void anArray_isAnObjectACloneableAndASerializable_andNoOtherClass() {
        assertTrue(mayTake(Object.class, String[].class));
        assertTrue(mayTake(Cloneable.class, int[].class));
        assertTrue(mayTake(Serializable.class, String[].class));
        assertFalse(mayTake(CharSequence.class, String[].class));
        assertFalse(mayTake(String[].class, String.class));
    }

    @Test
    void aPrimitiveTakesItselfOnly() {
        assertTrue(mayTake(int.class, int.class));
        assertFalse(mayTake(long.class, int.class));
        assertFalse(mayTake(Object.class, int.class));
        assertFalse(mayTake(int.class, Integer.class));
    }
}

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

import jakarta.annotation.security.RolesAllowed;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Top-level resource classes whose generic signatures name {@link SigMissing}, a class absent at run time: their methods
 * link, but reflection cannot read their generic parameter types, or the generic supertypes of a class
 * (BUG-20261211-46). Load them with {@link #loader}, never directly: the test class loader has {@code SigMissing}.
 */
final class SignatureFixtures {

    private SignatureFixtures() {
    }

    /** A fresh loader that defines the {@code Sig*} classes of this package itself and refuses {@link SigMissing}. */
    static ClassLoader loader(boolean classFilesReadable) {
        return UnlinkableHierarchy.hiding(SignatureFixtures.class.getPackageName() + ".Sig", SigMissing.class.getName(),
                classFilesReadable);
    }
}

/** Refused by {@link SignatureFixtures#loader}. */
enum SigMissing { INSTANCE }

interface SigListener<E> {
}

class SigBase1 {
    @RolesAllowed("admin") public void find(Collection<SigMissing> items) { /* stub: only its security annotations are read */ }
}

class SigRes1 extends SigBase1 {
    /** Overrides: the same erasure. */
    @Override public void find(Collection<SigMissing> items) { /* stub: only its security annotations are read */ }
    /** Overloads: a {@code List} is a {@code Collection}, but another erasure. */
    public void find(List<String> items) { /* stub: only its security annotations are read */ }
    public void find(Set<String> items) { /* stub: only its security annotations are read */ }
}

class SigBase2<T> {
    @RolesAllowed("admin") public void find(T item) { /* stub: only its security annotations are read */ }
}

class SigRes2 extends SigBase2<String> implements SigListener<SigMissing> {
    @Override public void find(String item) { /* stub: only its security annotations are read */ }
    public void find(Integer id) { /* stub: only its security annotations are read */ }
}

class SigBase4<T> {
    @RolesAllowed("admin") public void find(T item) { /* stub: only its security annotations are read */ }
}

/** {@code T} is a class absent at run time: no method that loaded takes it. */
class SigRes4 extends SigBase4<SigMissing> {
    public void find(Integer id) { /* stub: only its security annotations are read */ }
}

class SigBase6<T> {
    @RolesAllowed("admin") public void find(T item) { /* stub: only its security annotations are read */ }
}

class SigRes6 extends SigBase6<List<SigMissing>> {
    @Override public void find(List<SigMissing> items) { /* stub: only its security annotations are read */ }
    public void find(Set<String> items) { /* stub: only its security annotations are read */ }
}

interface SigApi<T> {
    @RolesAllowed("admin") void find(T item);
}

class SigRes7 implements SigApi<String>, SigListener<SigMissing> {
    @Override public void find(String item) { /* stub: only its security annotations are read */ }
    public void find(Integer id) { /* stub: only its security annotations are read */ }
}

/** Hands its own type parameter on, next to an interface that cannot be read. */
class SigMiddle8<X> extends SigBase2<X> implements SigListener<SigMissing> {
}

class SigRes8 extends SigMiddle8<String> {
    @Override public void find(String item) { /* stub: only its security annotations are read */ }
    public void find(Integer id) { /* stub: only its security annotations are read */ }
}

/** Cannot list its declared methods: read from its class file. */
class SigGenMid<T> {
    @RolesAllowed("admin") public void find(T item) { /* stub: only its security annotations are read */ }
    static SigMissing optionalFeature() { return SigMissing.INSTANCE; } // a method of an optional dependency
}

class SigGenRes extends SigGenMid<String> {
    @Override public void find(String item) { /* stub: only its security annotations are read */ }
    public void find(Integer id) { /* stub: only its security annotations are read */ }
}

class SigBase9<T extends CharSequence> {
    @RolesAllowed("admin") public void find(T[] items) { /* stub: only its security annotations are read */ }
}

/** An array of a type parameter, next to an interface that cannot be read. */
class SigRes9 extends SigBase9<String> implements SigListener<SigMissing> {
    @Override public void find(String[] items) { /* stub: only its security annotations are read */ }
    public void find(Integer[] items) { /* stub: only its security annotations are read */ }
}

class SigBase10 {
    @RolesAllowed("admin") public <U extends CharSequence> void find(U item) { /* stub: only its security annotations are read */ }
}

/** {@code U}, a type parameter of the method, has no argument: the erasure of its bound. */
class SigRes10 extends SigBase10 implements SigListener<SigMissing> {
    @Override public <U extends CharSequence> void find(U item) { /* stub: only its security annotations are read */ }
    public void find(String item) { /* stub: only its security annotations are read */ }
}

/** Cannot list its declared methods, and gives a bounded type parameter an array. */
class SigGenArrayMid<T extends CharSequence> {
    @RolesAllowed("admin") public void find(T[] items) { /* stub: only its security annotations are read */ }
    static SigMissing optionalFeature() { return SigMissing.INSTANCE; } // a method of an optional dependency
}

class SigGenArrayRes extends SigGenArrayMid<String> {
    @Override public void find(String[] items) { /* stub: only its security annotations are read */ }
    public void find(Integer[] items) { /* stub: only its security annotations are read */ }
}

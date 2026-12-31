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

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.RolesAllowed;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleParameterAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;

/**
 * Top-level classes whose superclass cannot list its declared methods (one names {@link BrgMissing}, a class absent at
 * run time), so that its class file says what it declares. Load them with {@link #loader}, never directly: the test
 * class loader has {@code BrgMissing}.
 */
final class BridgeFixtures {

    private BridgeFixtures() {
    }

    /** A fresh loader that defines the {@code Brg*} classes of this package itself and refuses {@link BrgMissing}. */
    static ClassLoader loader(boolean classFilesReadable) {
        return UnlinkableHierarchy.hiding(BridgeFixtures.class.getPackageName() + ".Brg", BrgMissing.class.getName(),
                classFilesReadable);
    }

    /**
     * As {@link #loader}, but the bridge methods lose their annotations, as a compiler that does not copy them to the
     * bridge leaves them: what the bridge calls is then the only place the annotation is.
     */
    static ClassLoader loaderWithoutBridgeAnnotations() {
        return UnlinkableHierarchy.hiding(BridgeFixtures.class.getPackageName() + ".Brg", BrgMissing.class.getName(),
                BridgeFixtures::withoutBridgeAnnotations);
    }

    /**
     * As {@link #loader}, but the bridge methods carry {@code @RolesAllowed("bridge")} instead of what the compiler
     * copied: the bridge and the method it calls then say different things.
     */
    static ClassLoader loaderWithBridgeRole() {
        return UnlinkableHierarchy.hiding(BridgeFixtures.class.getPackageName() + ".Brg", BrgMissing.class.getName(),
                BridgeFixtures::withBridgeRole);
    }

    private static byte[] withBridgeRole(byte[] classFile) {
        ClassFile api = ClassFile.of();
        Annotation roles = Annotation.of(ClassDesc.of(RolesAllowed.class.getName()),
                AnnotationElement.ofString("value", "bridge"));
        return api.transformClass(api.parse(classFile), ClassTransform.transformingMethods(
                method -> method.flags().has(AccessFlag.BRIDGE),
                MethodTransform.dropping(RuntimeVisibleAnnotationsAttribute.class::isInstance)
                        .andThen(MethodTransform.endHandler(builder ->
                                builder.with(RuntimeVisibleAnnotationsAttribute.of(roles))))));
    }

    private static byte[] withoutBridgeAnnotations(byte[] classFile) {
        ClassFile api = ClassFile.of();
        return api.transformClass(api.parse(classFile), ClassTransform.transformingMethods(
                method -> method.flags().has(AccessFlag.BRIDGE),
                MethodTransform.dropping(element -> element instanceof RuntimeVisibleAnnotationsAttribute
                        || element instanceof RuntimeVisibleParameterAnnotationsAttribute)));
    }
}

/** Refused by {@link BridgeFixtures#loader}. */
enum BrgMissing { INSTANCE }

interface BrgApi<T> {
    void create(T item);
}

/** A typed override of the generic declaration: javac adds the bridge {@code create(Object)}. */
class BrgDenyingMiddle implements BrgApi<String> {
    @DenyAll @Override public void create(String item) { /* stub: only its security annotations are read */ }
    static BrgMissing optionalFeature() { return BrgMissing.INSTANCE; } // a method of an optional dependency
}

class BrgDenyingRes extends BrgDenyingMiddle {
}

@RolesAllowed("staff")
class BrgClassLevelMiddle implements BrgApi<String> {
    @Override public void create(String item) { /* stub: only its security annotations are read */ }
    static BrgMissing optionalFeature() { return BrgMissing.INSTANCE; } // a method of an optional dependency
}

class BrgClassLevelRes extends BrgClassLevelMiddle {
}

/** The declaration of the bound of `X`, handed on to the supertype. */
class BrgRepo<T> {
    @DenyAll public void create(T item) { /* stub: only its security annotations are read */ }
    static BrgMissing optionalFeature() { return BrgMissing.INSTANCE; } // a method of an optional dependency
}

class BrgBoundedRes<X extends Number> extends BrgRepo<X> {
    @Override public void create(X item) { /* stub: only its security annotations are read */ }
}

/** A type variable without a bound has the erasure {@code Object}. */
class BrgUnboundedRes<X> extends BrgRepo<X> {
    @Override public void create(X item) { /* stub: only its security annotations are read */ }
}

/** A type variable bounded by another one: the erasure of the first bound of each, followed. */
class BrgChainedRes<Y extends CharSequence, X extends Y> extends BrgRepo<X> {
    @Override public void create(X item) { /* stub: only its security annotations are read */ }
}

/** A raw extension: `create(Number)` overloads `create(Object)`, it does not override it. */
@SuppressWarnings({"rawtypes", "unchecked"})
class BrgRawRes<X extends Number> extends BrgRepo {
    public void create(Number item) { /* stub: only its security annotations are read */ }
}

/** A typed override: javac adds the bridge {@code create(Object)}, which the erased declaration reaches. */
class BrgStringRes extends BrgRepo<String> {
    @Override public void create(String item) { /* stub: only its security annotations are read */ }
}

class BrgArrayRepo<T> {
    @DenyAll public void create(T[] items) { /* stub: only its security annotations are read */ }
    static BrgMissing optionalFeature() { return BrgMissing.INSTANCE; } // a method of an optional dependency
}

class BrgArrayRes<X extends Number> extends BrgArrayRepo<X> {
    @Override public void create(X[] items) { /* stub: only its security annotations are read */ }
}

/** An intersection bound: the erasure is the first bound. */
class BrgIntersectionRes<X extends Runnable & java.io.Serializable> extends BrgRepo<X> {
    @Override public void create(X item) { /* stub: only its security annotations are read */ }
}

/** The type variable handed on is declared by the enclosing class. */
class BrgOuter<T extends Number> {
    class Inner extends BrgRepo<T> {
        @Override public void create(T item) { /* stub: only its security annotations are read */ }
    }
}

/** A variable bounded by a variable of the enclosing class: the erasure of its bound is unknown here. */
class BrgBoundedOuter<T extends Number> {
    class Inner<X extends T> extends BrgRepo<X> {
        @Override public void create(X item) { /* stub: only its security annotations are read */ }
    }
}

/** A typed override whose target carries a role; the test gives the bridge another one. */
class BrgRolesMiddle implements BrgApi<String> {
    @RolesAllowed("target") @Override public void create(String item) { /* stub: only its security annotations are read */ }
    static BrgMissing optionalFeature() { return BrgMissing.INSTANCE; } // a method of an optional dependency
}

class BrgRolesRes extends BrgRolesMiddle {
}

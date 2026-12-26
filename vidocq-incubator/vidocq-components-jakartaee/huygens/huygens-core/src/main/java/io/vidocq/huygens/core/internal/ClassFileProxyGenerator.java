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
package io.vidocq.huygens.core.internal;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The primary {@link ProxyGenerator}: generates the contextual proxy class with the
 * Class-File API (JEP 484, final in JDK 24) and defines it in this package. Each
 * interface method is dispatched directly in bytecode — no reflection at invocation
 * time: the context captured at creation is applied ({@code captured.begin()}), the
 * call runs on the delegate, and the previous context is restored in a catch-all
 * handler, exceptions included. {@code Object} methods delegate to the instance
 * without context, like the fallback handler.
 *
 * <p>Generation refuses what it cannot do and the factory then falls back to the
 * documented JDK dynamic proxy: sealed or non-public interfaces, interfaces whose
 * package is not exported to this module (an {@code addReads} edge is added when the
 * module is readable but the package check fails only at invocation time — we check
 * the export upfront).
 */
final class ClassFileProxyGenerator implements ProxyGenerator {

    private static final ClassDesc CD_OBJECT = ClassDesc.ofDescriptor("Ljava/lang/Object;");
    private static final ClassDesc CD_MAP = ClassDesc.ofDescriptor("Ljava/util/Map;");
    private static final ClassDesc CD_CAPTURED =
            ClassDesc.ofDescriptor("Lio/vidocq/huygens/core/internal/ContextCapture$CapturedContext;");
    private static final ClassDesc CD_RESTORER_IFACE =
            ClassDesc.ofDescriptor("Ljakarta/enterprise/concurrent/spi/ThreadContextRestorer;");
    private static final ClassDesc CD_CONTEXTUAL_PROXY =
            ClassDesc.ofDescriptor("Lio/vidocq/huygens/core/internal/ContextualProxy;");
    private static final MethodTypeDesc MTD_BEGIN =
            MethodTypeDesc.ofDescriptor("()Lio/vidocq/huygens/core/internal/ContextCapture$Restorer;");
    private static final MethodTypeDesc MTD_END_CONTEXT = MethodTypeDesc.ofDescriptor("()V");
    private static final MethodTypeDesc MTD_INIT = MethodTypeDesc.ofDescriptor(
            "(Ljava/lang/Object;Lio/vidocq/huygens/core/internal/ContextCapture$CapturedContext;Ljava/util/Map;)V");
    private static final MethodTypeDesc MTD_PROPS = MethodTypeDesc.ofDescriptor("()Ljava/util/Map;");

    private static final AtomicInteger COUNTER = new AtomicInteger();

    /** The generated proxy's field names, repeated in the bytecode emitters. */
    private static final String FIELD_DELEGATE = "delegate";
    private static final String FIELD_CAPTURED = "captured";
    private static final String FIELD_PROPS = "props";

    private final Map<List<Class<?>>, Class<?>> cache = new ConcurrentHashMap<>();

    @Override
    public Class<?> generate(List<Class<?>> interfaces) {
        return cache.computeIfAbsent(List.copyOf(interfaces), key -> {
            try {
                return generateUncached(key);
            } catch (ProxyGenerationException e) {
                throw e;
            } catch (Exception e) {
                throw new ProxyGenerationException("generation failed", e);
            }
        });
    }

    private Class<?> generateUncached(List<Class<?>> interfaces) throws IllegalAccessException {
        checkAccess(interfaces);
        var className = "io.vidocq.huygens.core.internal.ContextualProxyGen" + COUNTER.incrementAndGet();
        var thisDesc = ClassDesc.ofDescriptor("L" + className.replace('.', '/') + ";");
        byte[] bytes = ClassFile.of(ClassFile.StackMapsOption.GENERATE_STACK_MAPS)
                .build(thisDesc, cls -> buildClass(cls, thisDesc, interfaces));
        return MethodHandles.lookup().defineClass(bytes);
    }

    /**
     * Refuses what the generated class could not do; the factory catches
     * {@link ProxyGenerationException} and falls back to the JDK dynamic proxy.
     * An interface that is not effectively public is still acceptable when it lives
     * in this very package and module — the generated class is defined here.
     */
    private static void checkAccess(List<Class<?>> interfaces) {
        var ourModule = ClassFileProxyGenerator.class.getModule();
        var ourPackage = ClassFileProxyGenerator.class.getPackageName();
        for (var intf : interfaces) {
            if (intf.isSealed()) {
                throw new ProxyGenerationException("sealed interface " + intf.getName());
            }
            checkVisibility(intf, ourModule, ourPackage);
        }
    }

    private static void checkVisibility(Class<?> intf, Module ourModule, String ourPackage) {
        var module = intf.getModule();
        if (isEffectivelyPublic(intf)) {
            checkExported(intf, module, ourModule);
        } else if (module != ourModule || !intf.getPackageName().equals(ourPackage)) {
            throw new ProxyGenerationException(
                    "non-public interface " + intf.getName() + " outside package " + ourPackage);
        }
    }

    /** Public through the whole enclosing chain — the generated class implements the interface directly. */
    private static boolean isEffectivelyPublic(Class<?> intf) {
        for (Class<?> c = intf; c != null; c = c.getEnclosingClass()) {
            if (!Modifier.isPublic(c.getModifiers())) {
                return false;
            }
        }
        return true;
    }

    private static void checkExported(Class<?> intf, Module module, Module ourModule) {
        if (module == ourModule || !module.isNamed()) {
            return;
        }
        if (!ourModule.canRead(module)) {
            // Caller-sensitive: this code runs inside ourModule.
            ourModule.addReads(module);
        }
        if (!module.isExported(intf.getPackageName(), ourModule)) {
            throw new ProxyGenerationException(
                    "package " + intf.getPackageName() + " is not exported to " + ourModule);
        }
    }

    private static void buildClass(ClassBuilder cls, ClassDesc thisDesc, List<Class<?>> interfaces) {
        var interfaceDescs = new ArrayList<ClassDesc>();
        interfaceDescs.add(CD_CONTEXTUAL_PROXY);
        for (var intf : interfaces) {
            interfaceDescs.add(ClassDesc.ofDescriptor(descriptor(intf)));
        }
        cls.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL, AccessFlag.SUPER);
        cls.withSuperclass(CD_OBJECT);
        cls.withInterfaceSymbols(interfaceDescs);
        cls.withField(FIELD_DELEGATE, CD_OBJECT, AccessFlag.PRIVATE.mask() | AccessFlag.FINAL.mask());
        cls.withField(FIELD_CAPTURED, CD_CAPTURED, AccessFlag.PRIVATE.mask() | AccessFlag.FINAL.mask());
        cls.withField(FIELD_PROPS, CD_MAP, AccessFlag.PRIVATE.mask() | AccessFlag.FINAL.mask());

        // (Object delegate, CapturedContext captured, Map props)
        cls.withMethodBody("<init>", MTD_INIT, AccessFlag.PUBLIC.mask(), cb -> {
            cb.aload(0);
            cb.invokespecial(CD_OBJECT, "<init>", MethodTypeDesc.ofDescriptor("()V"), false);
            cb.aload(0);
            cb.aload(1);
            cb.fieldAccess(Opcode.PUTFIELD, thisDesc, FIELD_DELEGATE, CD_OBJECT);
            cb.aload(0);
            cb.aload(2);
            cb.fieldAccess(Opcode.PUTFIELD, thisDesc, FIELD_CAPTURED, CD_CAPTURED);
            cb.aload(0);
            cb.aload(3);
            cb.fieldAccess(Opcode.PUTFIELD, thisDesc, FIELD_PROPS, CD_MAP);
            cb.return_(TypeKind.VOID);
        });

        // ContextualProxy.executionProperties()
        cls.withMethodBody("executionProperties", MTD_PROPS, AccessFlag.PUBLIC.mask(), cb -> {
            cb.aload(0);
            cb.fieldAccess(Opcode.GETFIELD, thisDesc, FIELD_PROPS, CD_MAP);
            cb.areturn();
        });

        // Object methods: delegate to the instance, without context (same as the fallback).
        objectMethod(cls, thisDesc, "toString", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"));
        objectMethod(cls, thisDesc, "hashCode", MethodTypeDesc.ofDescriptor("()I"));
        cls.withMethodBody("equals", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)Z"), AccessFlag.PUBLIC.mask(),
                cb -> {
                    cb.aload(0);
                    cb.fieldAccess(Opcode.GETFIELD, thisDesc, FIELD_DELEGATE, CD_OBJECT);
                    cb.aload(1);
                    cb.invoke(Opcode.INVOKEVIRTUAL, CD_OBJECT, "equals",
                            MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)Z"), false);
                    cb.ireturn();
                });

        // Interface methods, deduplicated by erased signature.
        Set<String> seen = new HashSet<>();
        for (var intf : interfaces) {
            for (Method m : intf.getMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) && !m.isBridge() && !m.isSynthetic()) {
                    var mtd = MethodTypeDesc.ofDescriptor(methodDescriptor(m.getReturnType(), m.getParameterTypes()));
                    if (seen.add(m.getName() + mtd.descriptorString())) {
                        dispatchMethod(cls, thisDesc, intf, m, mtd);
                    }
                }
            }
        }
    }

    private static void objectMethod(ClassBuilder cls, ClassDesc thisDesc, String name, MethodTypeDesc mtd) {
        cls.withMethodBody(name, mtd, AccessFlag.PUBLIC.mask(), cb -> {
            cb.aload(0);
            cb.fieldAccess(Opcode.GETFIELD, thisDesc, FIELD_DELEGATE, CD_OBJECT);
            cb.invoke(Opcode.INVOKEVIRTUAL, CD_OBJECT, name, mtd, false);
            cb.return_(TypeKind.from(mtd.returnType()));
        });
    }

    /**
     * One interface method: {@code restorer = captured.begin(); try { return delegate.m(args); }
     * finally { restorer.end(); } } — the finally is a catch-all handler over the call
     * only, so a throwing {@code begin()} propagates without touching the restorer.
     */
    private static void dispatchMethod(ClassBuilder cls, ClassDesc thisDesc, Class<?> intf, Method m,
            MethodTypeDesc mtd) {
        var paramTypes = m.getParameterTypes();
        var returnType = m.getReturnType();
        var returnKind = returnType == void.class ? TypeKind.VOID : TypeKind.from(returnType);
        cls.withMethodBody(m.getName(), mtd, AccessFlag.PUBLIC.mask(), cb -> {
            int restorerSlot = cb.allocateLocal(TypeKind.REFERENCE);
            int resultSlot = returnKind == TypeKind.VOID ? -1 : cb.allocateLocal(returnKind);
            int exceptionSlot = cb.allocateLocal(TypeKind.REFERENCE);
            Label tryStart = cb.newLabel();
            Label tryEnd = cb.newLabel();
            Label handler = cb.newLabel();

            // restorer = this.captured.begin() — outside the protected range.
            cb.aload(0);
            cb.fieldAccess(Opcode.GETFIELD, thisDesc, FIELD_CAPTURED, CD_CAPTURED);
            cb.invoke(Opcode.INVOKEVIRTUAL, CD_CAPTURED, "begin", MTD_BEGIN, false);
            cb.storeLocal(TypeKind.REFERENCE, restorerSlot);

            cb.labelBinding(tryStart);
            // result = this.delegate.m(args)
            cb.aload(0);
            cb.fieldAccess(Opcode.GETFIELD, thisDesc, FIELD_DELEGATE, CD_OBJECT);
            int slot = 1;
            for (var paramType : paramTypes) {
                var kind = TypeKind.from(paramType);
                cb.loadLocal(kind, slot);
                slot += kind.slotSize();
            }
            cb.invoke(Opcode.INVOKEINTERFACE, ClassDesc.ofDescriptor(descriptor(intf)), m.getName(), mtd, true);
            if (returnKind != TypeKind.VOID) {
                cb.storeLocal(returnKind, resultSlot);
            }
            cb.labelBinding(tryEnd);
            // Normal path: restorer.endContext(); return result.
            cb.loadLocal(TypeKind.REFERENCE, restorerSlot);
            cb.invoke(Opcode.INVOKEINTERFACE, CD_RESTORER_IFACE, "endContext", MTD_END_CONTEXT, true);
            if (returnKind == TypeKind.VOID) {
                cb.return_(TypeKind.VOID);
            } else {
                cb.loadLocal(returnKind, resultSlot);
                cb.return_(returnKind);
            }
            // Catch-all handler over [tryStart, tryEnd): restorer.endContext(); rethrow.
            cb.labelBinding(handler);
            cb.storeLocal(TypeKind.REFERENCE, exceptionSlot);
            cb.loadLocal(TypeKind.REFERENCE, restorerSlot);
            cb.invoke(Opcode.INVOKEINTERFACE, CD_RESTORER_IFACE, "endContext", MTD_END_CONTEXT, true);
            cb.loadLocal(TypeKind.REFERENCE, exceptionSlot);
            cb.athrow();
            cb.exceptionCatchAll(tryStart, tryEnd, handler);
        });
    }

    private static String methodDescriptor(Class<?> returnType, Class<?>[] paramTypes) {
        var sb = new StringBuilder("(");
        for (var paramType : paramTypes) {
            sb.append(descriptor(paramType));
        }
        return sb.append(')').append(descriptor(returnType)).toString();
    }

    private static final Map<Class<?>, String> PRIMITIVE_DESCRIPTORS = Map.of(
            void.class, "V", boolean.class, "Z", byte.class, "B", char.class, "C", short.class, "S",
            int.class, "I", long.class, "J", float.class, "F", double.class, "D");

    private static String descriptor(Class<?> type) {
        if (type.isPrimitive()) {
            return PRIMITIVE_DESCRIPTORS.get(type);
        }
        if (type.isArray()) {
            // Class.getName() of an array is already in descriptor form.
            return type.getName().replace('.', '/');
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }

}

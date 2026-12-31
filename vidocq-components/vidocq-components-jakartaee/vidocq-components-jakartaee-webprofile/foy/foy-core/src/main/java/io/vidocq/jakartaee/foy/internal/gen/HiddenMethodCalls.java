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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.spi.gen.MethodCalls;
import io.vidocq.jakartaee.foy.spi.gen.MethodReference;
import jakarta.servlet.ServletException;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Emits a hidden {@link MethodCalls} class that calls methods the build generated no call of, as
 * {@link HiddenFactoryEmitter} does for a constructor: its class data is the list of their handles, and its
 * {@code call} is a {@code switch} that loads one as a constant and calls it with {@code invokeExact}, so that the JIT
 * compiler sees through it.
 */
final class HiddenMethodCalls {

    private static final ClassDesc SELF = ClassDesc.of(HiddenMethodCalls.class.getName());
    private static final ClassDesc EMITTED = ClassDesc.of(HiddenMethodCalls.class.getPackageName() + ".FoyMethodCalls");
    /** What every handle is adapted to: the target and the arguments, for the result. */
    private static final MethodType CALL = MethodType.methodType(Object.class, Object.class, Object[].class);
    private static final MethodTypeDesc CALL_DESC = CALL.describeConstable().orElseThrow();

    private HiddenMethodCalls() {
    }

    /**
     * Emits and defines the calls of {@code methods}.
     *
     * @param type    the class of the instances they are called on
     * @param methods the methods, each called by its index
     * @return their calls
     * @throws IllegalAccessException when one does not exist, or is out of reach: the package of {@code type} is
     *                                neither open to foy-core nor exported
     */
    static MethodCalls of(Class<?> type, List<MethodReference> methods) throws IllegalAccessException {
        HiddenMethodCalls.class.getModule().addReads(type.getModule());
        List<MethodHandle> handles = new ArrayList<>();
        for (MethodReference method : methods) {
            handles.add(handle(type, method));
        }
        MethodHandles.Lookup hidden = MethodHandles.lookup()
                .defineHiddenClassWithClassData(emit(methods.size()), List.copyOf(handles), true);
        try {
            return (MethodCalls) hidden.findConstructor(hidden.lookupClass(), MethodType.methodType(void.class))
                    .invoke();
        } catch (Throwable t) { // NOSONAR java:S1181 - MethodHandle.invoke declares it
            throw new IllegalStateException("cannot instantiate the hidden calls of " + type.getName(), t);
        }
    }

    /**
     * The calls of {@code methods}, for a {@link io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator}.
     *
     * @throws ServletException when one cannot be called, with what to write in the module descriptor
     */
    static MethodCalls orRefuse(Class<?> type, List<MethodReference> methods) throws ServletException {
        try {
            return of(type, methods);
        } catch (IllegalAccessException e) {
            throw new ServletException(e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- handles

    private static MethodHandle handle(Class<?> type, MethodReference method) throws IllegalAccessException {
        MethodHandle found;
        try {
            found = find(lookupIn(type), type, method);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            var failure = new IllegalAccessException("cannot call " + type.getName() + "." + method.name()
                    + method.type() + ": " + e.getMessage() + howToOpen(type));
            failure.initCause(e);
            throw failure;
        }
        if (method.isStatic()) {
            found = MethodHandles.dropArguments(found, 0, Object.class);
        }
        return found.asSpreader(Object[].class, method.type().parameterCount()).asType(CALL);
    }

    private static MethodHandle find(MethodHandles.Lookup lookup, Class<?> type, MethodReference method)
            throws NoSuchMethodException, IllegalAccessException {
        MethodHandle found = method.isStatic()
                ? lookup.findStatic(method.declaringClass(), method.name(), method.type())
                : lookup.findVirtual(type, method.name(), method.type());
        return found.asFixedArity();
    }

    /** The lookup of {@code type} when its package is open to foy-core, else foy-core's: the public ones only. */
    private static MethodHandles.Lookup lookupIn(Class<?> type) {
        MethodHandles.Lookup own = MethodHandles.lookup();
        try {
            return MethodHandles.privateLookupIn(type, own);
        } catch (IllegalAccessException _) {
            return own;
        }
    }

    private static String howToOpen(Class<?> type) {
        Module self = HiddenMethodCalls.class.getModule();
        return type.getModule().isOpen(type.getPackageName(), self) ? "" : "; compile it with foy-processor, or add 'opens "
                + type.getPackageName() + " to io.vidocq.jakartaee.foy.core' to its module descriptor";
    }

    // ---------------------------------------------------------------- class file

    private static byte[] emit(int methods) {
        return ClassFile.of().build(EMITTED, cb -> cb
                .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SYNTHETIC)
                .withInterfaceSymbols(MethodCalls.class.describeConstable().orElseThrow())
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, c -> c
                        .aload(0).invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .return_())
                .withMethodBody("call", CALL_DESC.insertParameterTypes(0, ConstantDescs.CD_int), ClassFile.ACC_PUBLIC,
                        c -> emitCall(c, methods)));
    }

    private static void emitCall(CodeBuilder c, int methods) {
        Label none = c.newLabel();
        List<SwitchCase> cases = IntStream.range(0, methods).mapToObj(i -> SwitchCase.of(i, c.newLabel())).toList();
        c.iload(1).lookupswitch(none, cases);
        for (SwitchCase each : cases) {
            c.labelBinding(each.target())
                    .ldc(DynamicConstantDesc.ofNamed(ConstantDescs.BSM_CLASS_DATA_AT, ConstantDescs.DEFAULT_NAME,
                            ConstantDescs.CD_MethodHandle, each.caseValue()))
                    .aload(2).aload(3)
                    .invokevirtual(ConstantDescs.CD_MethodHandle, "invokeExact", CALL_DESC)
                    .areturn();
        }
        c.labelBinding(none).iload(1)
                .invokestatic(SELF, "noMethod", MethodTypeDesc.of(IllegalArgumentException.class.describeConstable()
                        .orElseThrow(), ConstantDescs.CD_int))
                .athrow();
    }

    /** Called by the emitted class. */
    static IllegalArgumentException noMethod(int method) {
        return new IllegalArgumentException("no method " + method);
    }
}

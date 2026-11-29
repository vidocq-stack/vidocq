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
package io.vidocq.archrules;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.Set;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.Source;

/**
 * The lock-free pattern the reflection rule lets through (Vidocq/vidocq#712): a class that takes a
 * {@code VarHandle} on its own field, {@code MethodHandles.lookup().findVarHandle(Self.class, "state", int.class)},
 * reads no member of another class. The same call on any other class is a deep access, and stays a violation.
 *
 * <p>ArchUnit does not keep the arguments of a call, so the class file of the caller is read with the Class-File
 * API: the call is spared when its first argument is the literal {@code Self.class} of the calling class itself. A
 * {@code Class} held in a variable or a parameter, or a class file that cannot be read, is not spared.
 */
final class OwnVarHandles {

    /** The calls this applies to; their first argument is the class whose field is looked up. */
    private static final Set<String> VAR_HANDLE_LOOKUPS = Set.of("findVarHandle", "findStaticVarHandle");

    /** The arguments of those calls: the class, the field name, the field type. */
    private static final int ARGUMENTS = 3;

    private OwnVarHandles() {
    }

    /** Whether {@code call} is a {@code findVarHandle} or {@code findStaticVarHandle} on the caller's own class. */
    static boolean onTheCallersOwnClass(JavaMethodCall call) {
        if (!VAR_HANDLE_LOOKUPS.contains(call.getTarget().getName())
                || !call.getTarget().getOwner().isEquivalentTo(MethodHandles.Lookup.class)) {
            return false;
        }
        JavaClass caller = call.getOriginOwner();
        Optional<ClassModel> model = classFile(caller);
        if (model.isEmpty()) {
            return false;
        }
        ClassDesc self = ClassDesc.of(caller.getName());
        boolean found = false;
        for (MethodModel method : model.get().methods()) {
            Optional<CodeModel> code = method.code();
            if (!method.methodName().equalsString(call.getOrigin().getName()) || code.isEmpty()) {
                continue;
            }
            int verdict = verdict(code.get(), call.getLineNumber(), self);
            if (verdict < 0) {
                return false;
            }
            found |= verdict > 0;
        }
        return found;
    }

    /**
     * Whether the {@code VarHandle} lookups of {@code code} on {@code line} all take {@code self}: {@code 1} when
     * they do, {@code -1} when one takes another class, {@code 0} when there is none on that line.
     */
    private static int verdict(CodeModel code, int line, ClassDesc self) {
        int current = -1;
        int verdict = 0;
        Deque<Instruction> previous = new ArrayDeque<>(ARGUMENTS);
        for (CodeElement element : code) {
            if (element instanceof LineNumber number) {
                current = number.line();
            }
            if (!(element instanceof Instruction instruction)) {
                continue;
            }
            if (current == line && instruction instanceof InvokeInstruction invoke
                    && VAR_HANDLE_LOOKUPS.contains(invoke.name().stringValue())) {
                if (previous.size() < ARGUMENTS || !loads(previous.peekFirst(), self)) {
                    return -1;
                }
                verdict = 1;
            }
            if (previous.size() == ARGUMENTS) {
                previous.removeFirst();
            }
            previous.addLast(instruction);
        }
        return verdict;
    }

    /** Whether {@code instruction} pushes the literal {@code Self.class}. */
    private static boolean loads(Instruction instruction, ClassDesc self) {
        return instruction instanceof ConstantInstruction.LoadConstantInstruction constant
                && constant.constantEntry() instanceof ClassEntry type
                && type.asSymbol().equals(self);
    }

    private static Optional<ClassModel> classFile(JavaClass type) {
        Optional<Source> source = type.getSource();
        if (source.isEmpty()) {
            return Optional.empty();
        }
        try (InputStream in = source.get().getUri().toURL().openStream()) {
            return Optional.of(ClassFile.of().parse(in.readAllBytes()));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the class file of " + type.getName(), e);
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
    }
}

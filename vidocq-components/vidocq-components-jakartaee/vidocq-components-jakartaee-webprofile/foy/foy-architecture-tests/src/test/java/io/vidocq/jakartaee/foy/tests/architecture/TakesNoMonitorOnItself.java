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
package io.vidocq.jakartaee.foy.tests.architecture;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.PseudoInstruction;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.List;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/**
 * The condition of {@link ArchitectureRules#NO_MONITOR_ON_AN_APPLICATION_OBJECT}: a class takes no monitor on its own
 * instance, with a {@code synchronized} method or a {@code synchronized (this)} block.
 *
 * <p>ArchUnit sees a {@code synchronized} method as a modifier but a block only as bytecode, so the class file is read
 * with the Class-File API: a block on {@code this} is {@code aload_0}, optionally {@code dup} and a store of the copy
 * that {@code javac} keeps to exit the block, then {@code monitorenter}.</p>
 */
final class TakesNoMonitorOnItself extends ArchCondition<JavaClass> {

    TakesNoMonitorOnItself() {
        super("take no monitor on their own instance (no synchronized method, no synchronized (this) block)");
    }

    @Override
    public void check(JavaClass javaClass, ConditionEvents events) {
        for (String problem : problemsOf(javaClass)) {
            events.add(SimpleConditionEvent.violated(javaClass, javaClass.getName() + " " + problem));
        }
    }

    /** The synchronized methods and the blocks on {@code this} of {@code javaClass}, one line each. */
    static List<String> problemsOf(JavaClass javaClass) {
        ClassModel model = classFileOf(javaClass);
        List<String> problems = new ArrayList<>();
        for (MethodModel method : model.methods()) {
            boolean isStatic = method.flags().has(AccessFlag.STATIC);
            String name = method.methodName().stringValue() + method.methodType().stringValue();
            if (method.flags().has(AccessFlag.SYNCHRONIZED)) {
                problems.add("declares synchronized method " + name
                        + (isStatic ? " (on its class)" : " (on its instance)"));
            }
            if (!isStatic && method.code().isPresent() && blockOnThis(method.code().get().elementList())) {
                problems.add("holds a synchronized (this) block in " + name);
            }
        }
        return problems;
    }

    /**
     * Whether the code enters a monitor on {@code this}: slot 0 loaded, possibly duplicated and stored, then
     * {@code monitorenter}. Any other instruction in between is another operand.
     */
    private static boolean blockOnThis(List<CodeElement> code) {
        boolean thisLoaded = false;
        for (CodeElement element : code) {
            switch (element) {
                case LoadInstruction load -> thisLoaded = load.typeKind() == TypeKind.REFERENCE && load.slot() == 0;
                case StoreInstruction _, StackInstruction _, PseudoInstruction _ -> {
                    // dup and the store of the copy javac keeps to exit the block, labels, line numbers: the
                    // operand stays the same object.
                }
                case MonitorInstruction monitor -> {
                    if (monitor.opcode() == Opcode.MONITORENTER && thisLoaded) return true;
                    thisLoaded = false;
                }
                default -> thisLoaded = false;
            }
        }
        return false;
    }

    private static ClassModel classFileOf(JavaClass javaClass) {
        String resource = javaClass.getName().replace('.', '/') + ".class";
        try (InputStream in = TakesNoMonitorOnItself.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("no class file for " + javaClass.getName());
            return ClassFile.of().parse(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + javaClass.getName(), e);
        }
    }
}

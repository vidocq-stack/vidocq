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
package io.vidocq.jakartaee.foy.websocket;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.SignatureAttribute;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The type arguments a class gives to generic interfaces of one parameter: {@code MessageHandler.Whole<T>},
 * {@code Encoder.Text<T>} and the like. They are erased at run time; the compiler keeps them in the
 * {@code Signature} attribute of the class file, which this class reads with the JDK Class-File API instead of the
 * reflective generic type API. It walks the superclasses and the interfaces, binding a type variable of a generic
 * supertype to the argument its subtype gives.
 */
final class TypeArguments {

    private final Set<Class<?>> wanted;
    private final Map<Class<?>, String> found = new HashMap<>();

    private TypeArguments(Set<Class<?>> wanted) {
        this.wanted = wanted;
    }

    /**
     * The descriptor of the type {@code type} gives to each interface of {@code wanted}, the erasure of a generic
     * one. An interface that {@code type} does not implement, or implements raw or with a type variable nothing
     * binds, is absent.
     *
     * @throws IllegalStateException when a class file is out of reach
     */
    static Map<Class<?>, String> of(Class<?> type, Set<Class<?>> wanted) {
        var arguments = new TypeArguments(wanted);
        arguments.walk(type, List.of());
        return Map.copyOf(arguments.found);
    }

    /** Reads {@code type}, whose type parameters stand for {@code arguments}: {@code null} for an unknown one. */
    private void walk(Class<?> type, List<String> arguments) {
        if (type == null || wanted.stream().noneMatch(w -> w.isAssignableFrom(type))) {
            return;
        }
        if (wanted.contains(type)) {
            if (arguments.size() == 1 && arguments.getFirst() != null) {
                found.putIfAbsent(type, arguments.getFirst());
            }
            return;
        }
        ClassSignature signature = signatureOf(classFile(type));
        Class<?>[] interfaces = type.getInterfaces();
        if (signature == null) {
            walk(type.getSuperclass(), List.of());
            for (Class<?> each : interfaces) {
                walk(each, List.of());
            }
            return;
        }
        Map<String, String> bindings = bindings(signature.typeParameters(), arguments);
        walk(type.getSuperclass(), erasures(signature.superclassSignature(), bindings));
        // The class file lists the interfaces and their signatures in the same order.
        for (int i = 0; i < interfaces.length; i++) {
            walk(interfaces[i], erasures(signature.superinterfaceSignatures().get(i), bindings));
        }
    }

    /** The type variables bound to {@code arguments}; none when the subtype gives none (a raw one). */
    private static Map<String, String> bindings(List<Signature.TypeParam> parameters, List<String> arguments) {
        var bound = new HashMap<String, String>();
        if (parameters.size() == arguments.size()) {
            for (int i = 0; i < parameters.size(); i++) {
                bound.put(parameters.get(i).identifier(), arguments.get(i));
            }
        }
        return bound;
    }

    /** The erasure of each type argument of {@code type}, {@code null} for one that is not known. */
    private static List<String> erasures(Signature.ClassTypeSig type, Map<String, String> bindings) {
        var erasures = new ArrayList<String>();
        for (Signature.TypeArg argument : type.typeArgs()) {
            erasures.add(argument instanceof Signature.TypeArg.Bounded bounded
                    && bounded.wildcardIndicator() == Signature.TypeArg.Bounded.WildcardIndicator.NONE
                    ? erasure(bounded.boundType(), bindings) : null);
        }
        return erasures;
    }

    private static String erasure(Signature type, Map<String, String> bindings) {
        return switch (type) {
            case Signature.BaseTypeSig base -> String.valueOf(base.baseType());
            case Signature.ClassTypeSig named -> named.classDesc().descriptorString();
            case Signature.TypeVarSig variable -> bindings.get(variable.identifier());
            case Signature.ArrayTypeSig array -> {
                String component = erasure(array.componentSignature(), bindings);
                yield component == null ? null : "[" + component;
            }
        };
    }

    // ---------------------------------------------------------------- the methods of a generic superclass

    /** What the type parameters of {@code type} stand for when nothing binds them: the erasure of their bounds. */
    static Map<String, String> ownBounds(Class<?> type) {
        var bounds = new HashMap<String, String>();
        ClassSignature signature = signatureOf(classFile(type));
        if (signature != null) {
            for (Signature.TypeParam parameter : signature.typeParameters()) {
                Signature bound = parameter.classBound().or(() -> parameter.interfaceBounds().stream().findFirst())
                        .orElse(null);
                bounds.put(parameter.identifier(), bound == null ? Object.class.descriptorString()
                        : erasure(bound, bounds));
            }
        }
        return bounds;
    }

    /**
     * What the type parameters of {@code superclass} stand for in the class {@code model}, whose own stand for
     * {@code bindings}; none for a raw superclass.
     */
    static Map<String, String> superclassBindings(ClassModel model, Class<?> superclass,
                                                  Map<String, String> bindings) {
        ClassSignature signature = signatureOf(model);
        ClassSignature above = superclass == null || signature == null ? null : signatureOf(classFile(superclass));
        return above == null ? Map.of()
                : bindings(above.typeParameters(), erasures(signature.superclassSignature(), bindings));
    }

    /**
     * The descriptors of the parameters of {@code method}, then of its return type, as a class sees them where the
     * type variables of the declaring one stand for {@code bindings}.
     */
    static List<String> erasedSignature(MethodModel method, Map<String, String> bindings) {
        var erased = new ArrayList<String>();
        method.methodTypeSymbol().parameterList().forEach(p -> erased.add(p.descriptorString()));
        erased.add(method.methodTypeSymbol().returnType().descriptorString());
        method.findAttribute(Attributes.signature()).map(SignatureAttribute::asMethodSignature).ifPresent(generic -> {
            var visible = new HashMap<>(bindings);
            generic.typeParameters().forEach(own -> visible.remove(own.identifier()));
            var types = new ArrayList<>(generic.arguments());
            types.add(generic.result());
            for (int i = 0; i < types.size() && types.size() == erased.size(); i++) {
                String bound = erasure(types.get(i), visible);
                if (bound != null) {
                    erased.set(i, bound);
                }
            }
        });
        return erased;
    }

    // ---------------------------------------------------------------- class files

    /** The generic signature of a class file, {@code null} when it has none. */
    private static ClassSignature signatureOf(ClassModel model) {
        return model.findAttribute(Attributes.signature()).map(SignatureAttribute::asClassSignature).orElse(null);
    }

    /**
     * The class file of {@code type}.
     *
     * @throws IllegalStateException when it is out of reach
     */
    static ClassModel classFile(Class<?> type) {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("the class file of " + type.getName() + " cannot be read");
            }
            return ClassFile.of().parse(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("the class file of " + type.getName() + " cannot be read", e);
        }
    }
}

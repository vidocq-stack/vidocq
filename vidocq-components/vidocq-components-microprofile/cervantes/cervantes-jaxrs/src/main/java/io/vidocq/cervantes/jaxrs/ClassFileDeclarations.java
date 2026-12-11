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
package io.vidocq.cervantes.jaxrs;

import io.vidocq.cervantes.jaxrs.RolesAllowedDynamicFeature.Constraint;
import io.vidocq.cervantes.jaxrs.RolesAllowedDynamicFeature.Kind;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.AccessFlags;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The declarations a resource method overrides or implements in a type whose declared methods cannot all be linked,
 * read from the class file of that type (BUG-20261211-41).
 *
 * <p>{@code getDeclaredMethod} links every method a class declares: one that names a class missing at run time (a
 * method for an optional dependency) makes it throw a {@code NoClassDefFoundError}, whatever the method asked for. The
 * class file still says which methods the type declares and with which annotations, without loading any class.</p>
 *
 * <p>A declaration matches when it takes the parameter types of the method once the type arguments the resource class
 * gives are in, read from the generic signatures of the class files ({@link Signatures}, BUG-20261211-46). Without a
 * class file to read (a native image, a generated class), what the type declares is unknown, and reading fails: the
 * method is refused to everyone.</p>
 */
final class ClassFileDeclarations {

    private static final String DENY_ALL = DenyAll.class.descriptorString();
    private static final String ROLES_ALLOWED = RolesAllowed.class.descriptorString();
    private static final String PERMIT_ALL = PermitAll.class.descriptorString();
    private static final String OBJECT = Object.class.descriptorString();
    /** The supertypes of every array class (JLS 4.10.3). */
    private static final Set<String> ARRAY_SUPERTYPES = Set.of(OBJECT, Cloneable.class.descriptorString(),
            java.io.Serializable.class.descriptorString());

    private static final System.Logger LOG = System.getLogger(ClassFileDeclarations.class.getName());

    private ClassFileDeclarations() {
    }

    /**
     * The security annotation of each method of {@code type} that {@code method} overrides or implements
     * ({@link Constraint#NONE} for one without).
     *
     * @param unlinkable what reflection threw on {@code type}
     * @throws IllegalStateException when the class file of {@code type} cannot be read
     */
    static List<Constraint> in(Class<?> type, Method method, LinkageError unlinkable, Signatures signatures) {
        ClassModel model = parse(type, unlinkable);
        List<Constraint> found = new ArrayList<>();
        for (MethodModel declared : model.methods()) {
            if (overriddenBy(type, declared, method, signatures)) found.add(securityOf(declared));
        }
        LOG.log(System.Logger.Level.DEBUG, () -> "The methods of " + type.getName() + " cannot all be linked ("
                + unlinkable + "); its class file says what it declares for " + method);
        return found;
    }

    private static ClassModel parse(Class<?> type, LinkageError unlinkable) {
        ClassModel model = read(type);
        if (model == null) throw unreadable(type, unlinkable);
        return model;
    }

    /** The class file of {@code type}, or {@code null} when there is none to read (a native image, a generated class). */
    static ClassModel read(Class<?> type) {
        // A class file is never encapsulated in a named module: any module can read it as a resource.
        try (InputStream in = type.getResourceAsStream('/' + type.getName().replace('.', '/') + ".class")) {
            return in == null ? null : ClassFile.of().parse(in.readAllBytes());
        } catch (IOException | IllegalArgumentException _) {
            return null;
        }
    }

    private static IllegalStateException unreadable(Class<?> type, LinkageError unlinkable) {
        return new IllegalStateException("The methods of " + type.getName()
                + " cannot be linked, and its class file cannot be read", unlinkable);
    }

    private static boolean overriddenBy(Class<?> type, MethodModel declared, Method method, Signatures signatures) {
        AccessFlags flags = declared.flags();
        if (!declared.methodName().equalsString(method.getName())
                || flags.has(AccessFlag.PRIVATE) || flags.has(AccessFlag.STATIC)
                || flags.has(AccessFlag.BRIDGE) || flags.has(AccessFlag.SYNTHETIC)
                || declared.methodTypeSymbol().parameterCount() != method.getParameterCount()) {
            return false;
        }
        try {
            return signatures.overriddenBy(type, declared, method);
        } catch (RuntimeException _) {
            // The class file of a supertype cannot be read: the type arguments are unknown.
            return mayOverride(declared, method);
        }
    }

    private static boolean mayOverride(MethodModel declared, Method method) {
        List<ClassDesc> parameters = declared.methodTypeSymbol().parameterList();
        Class<?>[] actual = method.getParameterTypes();
        boolean generic = declared.findAttribute(Attributes.signature()).isPresent();
        boolean matches = true;
        for (int i = 0; i < actual.length && matches; i++) {
            matches = generic ? mayTake(parameters.get(i), actual[i]) : sameDescriptor(parameters.get(i), actual[i]);
        }
        return matches;
    }

    private static boolean sameDescriptor(ClassDesc parameter, Class<?> actual) {
        return parameter.descriptorString().equals(actual.descriptorString());
    }

    /**
     * Whether a generic parameter erased to {@code parameter} may take one of the class {@code actual}, its type
     * arguments unknown: its erasure must be {@code actual} or one of its supertypes (BUG-20261211-46). Decided from
     * the descriptors of {@code actual} and its supertypes, which are loaded already: no class is loaded by name, and a
     * class missing at run time is no supertype of a class that loaded.
     */
    static boolean mayTake(ClassDesc parameter, Class<?> actual) {
        String wanted = parameter.descriptorString();
        if (parameter.isPrimitive() || actual.isPrimitive()) return wanted.equals(actual.descriptorString());
        if (actual.isArray()) {
            if (!parameter.isArray()) return ARRAY_SUPERTYPES.contains(wanted);
            ClassDesc wantedComponent = parameter.componentType();
            Class<?> component = actual.componentType();
            return (wantedComponent.isPrimitive() || component.isPrimitive())
                    ? wantedComponent.descriptorString().equals(component.descriptorString())
                    : mayTake(wantedComponent, component);
        }
        return !parameter.isArray() && (OBJECT.equals(wanted) || isSupertype(wanted, actual));
    }

    /** Whether {@code actual}, a class or an interface, or one of its supertypes has the descriptor {@code wanted}. */
    private static boolean isSupertype(String wanted, Class<?> actual) {
        Set<Class<?>> seen = new HashSet<>();
        Deque<Class<?>> pending = new ArrayDeque<>(List.of(actual));
        while (!pending.isEmpty()) {
            Class<?> type = pending.poll();
            if (wanted.equals(type.descriptorString())) return true;
            if (seen.add(type)) {
                if (type.getSuperclass() != null) pending.add(type.getSuperclass());
                pending.addAll(List.of(type.getInterfaces()));
            }
        }
        return false;
    }

    /**
     * As {@link RolesAllowedDynamicFeature#readOn}: {@code @DenyAll}, else {@code @RolesAllowed},
     * else {@code @PermitAll}.
     */
    private static Constraint securityOf(MethodModel declared) {
        List<Annotation> annotations = declared.findAttribute(Attributes.runtimeVisibleAnnotations())
                .map(RuntimeVisibleAnnotationsAttribute::annotations).orElse(List.of());
        Constraint found = Constraint.NONE;
        for (Annotation annotation : annotations) {
            String descriptor = annotation.classSymbol().descriptorString();
            Constraint site = Constraint.NONE;
            if (DENY_ALL.equals(descriptor)) site = Constraint.DENY;
            else if (ROLES_ALLOWED.equals(descriptor)) site = rolesOf(annotation);
            else if (PERMIT_ALL.equals(descriptor)) site = Constraint.PERMIT;
            if (site.kind().compareTo(found.kind()) > 0) found = site;
        }
        return found;
    }

    private static Constraint rolesOf(Annotation rolesAllowed) {
        Set<String> roles = new LinkedHashSet<>();
        for (AnnotationElement element : rolesAllowed.elements()) {
            if (element.name().equalsString("value")) addRoles(element.value(), roles);
        }
        return new Constraint(Kind.ROLES_ALLOWED, List.of(Set.copyOf(roles)));
    }

    private static void addRoles(AnnotationValue value, Set<String> roles) {
        switch (value) {
            case AnnotationValue.OfArray array -> array.values().forEach(element -> addRoles(element, roles));
            case AnnotationValue.OfString role -> roles.add(role.stringValue());
            default -> throw new IllegalStateException("Unexpected @RolesAllowed value " + value);
        }
    }

    /**
     * The generic signatures of a resource class and its supertypes, read from their class files without loading any
     * class (BUG-20261211-46). Reflection reads a generic signature whole: one that names a class missing at run time,
     * {@code List<Missing>} or an interface {@code Listener<Missing>}, cannot be read at all, and would hide the type
     * arguments the others give. The class file names each class instead.
     *
     * <p>A declaration matches when, once the type arguments are in, each of its parameters has the erasure of the
     * parameter of the method: a parameter of a class missing at run time never has the erasure of a parameter of a
     * method that loaded. A type variable nothing gives an argument has the erasure javac wrote in the descriptor.</p>
     */
    static final class Signatures {

        private final Class<?> resourceClass;
        private final Map<Class<?>, ClassModel> models = new HashMap<>();
        /** The erased descriptor of the type argument of each type parameter; computed on first use. */
        private Map<Variable, String> arguments;

        /** A type parameter of a class. */
        private record Variable(Class<?> owner, String name) { }

        /** @param resourceClass the class whose supertypes are searched, the one that gives them their type arguments */
        Signatures(Class<?> resourceClass) {
            this.resourceClass = resourceClass;
        }

        /**
         * Whether {@code candidate}, a method {@code type} declares, is the declaration {@code method} overrides.
         *
         * @throws IllegalStateException when a class file cannot be read
         */
        boolean overriddenBy(Class<?> type, Method candidate, Method method) {
            StringBuilder descriptor = new StringBuilder("(");
            for (Class<?> parameter : candidate.getParameterTypes()) descriptor.append(parameter.descriptorString());
            descriptor.append(')').append(candidate.getReturnType().descriptorString());
            for (MethodModel declared : model(type).methods()) {
                if (declared.methodName().equalsString(candidate.getName())
                        && declared.methodType().equalsString(descriptor.toString())) {
                    return overriddenBy(type, declared, method);
                }
            }
            throw new IllegalStateException("The class file of " + type.getName() + " does not declare " + candidate);
        }

        /**
         * Whether {@code declared}, a method of the class file of {@code type}, is the declaration {@code method}
         * overrides: the same arity, and each parameter of the erasure of the parameter of {@code method}.
         *
         * @throws IllegalStateException when a class file cannot be read
         */
        boolean overriddenBy(Class<?> type, MethodModel declared, Method method) {
            List<ClassDesc> erased = declared.methodTypeSymbol().parameterList();
            Class<?>[] actual = method.getParameterTypes();
            if (erased.size() != actual.length) return false;
            List<Signature> generic = List.of();
            Set<String> methodVariables = Set.of();
            Optional<SignatureAttribute> attribute = declared.findAttribute(Attributes.signature());
            if (attribute.isPresent()) {
                MethodSignature signature = attribute.get().asMethodSignature();
                generic = signature.arguments();
                methodVariables = names(signature.typeParameters());
            }
            boolean matches = true;
            for (int i = 0; i < actual.length && matches; i++) {
                String erasure = generic.size() == erased.size()
                        ? erasure(generic.get(i), type, methodVariables, arguments()) : null;
                matches = (erasure != null ? erasure : erased.get(i).descriptorString())
                        .equals(actual[i].descriptorString());
            }
            return matches;
        }

        /**
         * The descriptor of the erasure of {@code signature}, written in {@code owner}, once the type arguments are in;
         * {@code null} for a type variable nothing gives an argument, whose erasure is the one javac wrote.
         */
        private static String erasure(Signature signature, Class<?> owner, Set<String> methodVariables,
                Map<Variable, String> arguments) {
            return switch (signature) {
                case Signature.BaseTypeSig base -> String.valueOf(base.baseType());
                case Signature.ClassTypeSig type -> type.classDesc().descriptorString();
                case Signature.ArrayTypeSig array -> {
                    String component = erasure(array.componentSignature(), owner, methodVariables, arguments);
                    yield component == null ? null : "[" + component;
                }
                case Signature.TypeVarSig variable -> methodVariables.contains(variable.identifier()) ? null
                        : arguments.get(new Variable(owner, variable.identifier()));
            };
        }

        /** What {@link #resourceClass} and its supertypes give the type parameters of the types they extend. */
        private Map<Variable, String> arguments() {
            if (arguments == null) {
                Map<Variable, String> found = new HashMap<>();
                Set<Class<?>> seen = new HashSet<>();
                Deque<Class<?>> pending = new ArrayDeque<>(List.of(resourceClass));
                while (!pending.isEmpty()) {
                    Class<?> type = pending.poll();
                    if (seen.add(type)) bindSupertypes(type, found, pending);
                }
                arguments = found;
            }
            return arguments;
        }

        private void bindSupertypes(Class<?> type, Map<Variable, String> found, Deque<Class<?>> pending) {
            List<Class<?>> supertypes = new ArrayList<>(List.of(type.getInterfaces()));
            if (type.getSuperclass() != null) supertypes.add(type.getSuperclass());
            pending.addAll(supertypes);
            Optional<SignatureAttribute> attribute = model(type).findAttribute(Attributes.signature());
            if (attribute.isEmpty()) return; // a type that gives no type argument
            var signature = attribute.get().asClassSignature();
            List<Signature.ClassTypeSig> parents = new ArrayList<>(signature.superinterfaceSignatures());
            parents.add(signature.superclassSignature());
            for (Signature.ClassTypeSig parent : parents) {
                String descriptor = parent.classDesc().descriptorString();
                for (Class<?> supertype : supertypes) {
                    if (supertype.descriptorString().equals(descriptor)) bind(type, parent, supertype, found);
                }
            }
        }

        /** Records the erasure of each type argument {@code parent}, a supertype of {@code type}, gives. */
        private void bind(Class<?> type, Signature.ClassTypeSig parent, Class<?> supertype, Map<Variable, String> found) {
            List<Signature.TypeArg> typeArguments = parent.typeArgs();
            if (typeArguments.isEmpty()) return;
            List<String> parameters = model(supertype).findAttribute(Attributes.signature())
                    .map(attribute -> names(attribute.asClassSignature().typeParameters())).map(List::copyOf)
                    .orElse(List.of());
            for (int i = 0; i < Math.min(parameters.size(), typeArguments.size()); i++) {
                if (typeArguments.get(i) instanceof Signature.TypeArg.Bounded bounded
                        && bounded.wildcardIndicator() == Signature.TypeArg.Bounded.WildcardIndicator.NONE) {
                    String erasure = erasure(bounded.boundType(), type, Set.of(), found);
                    if (erasure != null) found.put(new Variable(supertype, parameters.get(i)), erasure);
                }
            }
        }

        private static Set<String> names(List<Signature.TypeParam> parameters) {
            Set<String> names = new LinkedHashSet<>();
            for (Signature.TypeParam parameter : parameters) names.add(parameter.identifier());
            return names;
        }

        private ClassModel model(Class<?> type) {
            ClassModel model = models.computeIfAbsent(type, ClassFileDeclarations::read);
            if (model == null) throw new IllegalStateException("The class file of " + type.getName() + " cannot be read");
            return model;
        }
    }
}

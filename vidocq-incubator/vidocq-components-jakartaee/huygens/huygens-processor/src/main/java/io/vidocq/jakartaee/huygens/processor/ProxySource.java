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
package io.vidocq.jakartaee.huygens.processor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * The source text of the classes the processor generates: one contextual proxy
 * per interface list, and the {@code ContextualProxyProvider} of a package. Every
 * name is written fully qualified: the generated classes import nothing.
 */
final class ProxySource {

    /** One entry of a provider: the interface list and the proxy class that answers it. */
    record ProviderEntry(List<String> interfaces, String proxyClass) {
    }

    /** A forwarding method, with the signature it has in the cast interface. */
    private record MethodModel(String castInterface, String typeParameters, String returnType, String name,
            List<String> parameterTypes, List<String> parameterNames, List<String> thrownTypes) {
    }

    /** The methods of a proxy, or the reason no proxy can be generated for its interfaces. */
    private record MethodSet(List<MethodModel> methods, String problem) {
    }

    /** A collected method and the interface that declares it, to tell an override from a clash. */
    private record Collected(MethodModel model, TypeElement declaring) {
    }

    private final Types types;
    private final Elements elements;
    private final Set<String> objectMethods = new HashSet<>();

    ProxySource(ProcessingEnvironment processingEnv) {
        this.types = processingEnv.getTypeUtils();
        this.elements = processingEnv.getElementUtils();
        if (elements.getTypeElement("java.lang.Object") instanceof TypeElement object) {
            for (Element member : object.getEnclosedElements()) {
                if (member.getKind() == ElementKind.METHOD && !member.getModifiers().contains(Modifier.STATIC)) {
                    objectMethods.add(signatureKey((ExecutableElement) member));
                }
            }
        }
    }

    /**
     * The reason no proxy can be generated for these interfaces, or null when the
     * proxy can be generated. A list that cannot be proxied is left to the
     * reflective fallback of the runtime, so the build of the application never
     * breaks.
     */
    String unsupportedReason(List<TypeElement> interfaces) {
        for (TypeElement intf : interfaces) {
            if (intf.getModifiers().contains(Modifier.SEALED)) {
                // A final class cannot implement a sealed interface.
                return intf.getQualifiedName() + " is a sealed interface";
            }
        }
        return methodSet(interfaces).problem();
    }

    /**
     * The source of the proxy class of one interface list. The caller has checked
     * {@link #unsupportedReason(List)} first.
     */
    String proxy(String packageName, String className, List<TypeElement> interfaces) {
        List<MethodModel> methods = methodSet(interfaces).methods();
        Set<String> parameterNames = new HashSet<>();
        for (MethodModel method : methods) {
            parameterNames.addAll(method.parameterNames());
        }
        // The generated identifiers must not be shadowed by a parameter of a forwarded method.
        String instanceField = freshName("instance", parameterNames);
        String contextField = freshName("context", parameterNames);
        String scopeVariable = freshName("scope", parameterNames);
        StringBuilder source = new StringBuilder();
        if (!packageName.isEmpty()) {
            source.append("package ").append(packageName).append(";\n\n");
        }
        source.append("public final class ").append(className).append(" implements ");
        for (int i = 0; i < interfaces.size(); i++) {
            if (i > 0) {
                source.append(", ");
            }
            source.append(interfaces.get(i).getQualifiedName());
        }
        source.append(", io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo {\n\n");
        source.append("    private final Object ").append(instanceField).append(";\n");
        source.append("    private final io.vidocq.jakartaee.huygens.core.spi.ContextRunner ")
                .append(contextField).append(";\n\n");
        source.append("    public ").append(className).append("(Object ").append(instanceField)
                .append(", io.vidocq.jakartaee.huygens.core.spi.ContextRunner ").append(contextField).append(") {\n");
        source.append("        this.").append(instanceField).append(" = ").append(instanceField).append(";\n");
        source.append("        this.").append(contextField).append(" = ").append(contextField).append(";\n");
        source.append("    }\n");
        for (MethodModel method : methods) {
            source.append("\n    @Override\n");
            source.append("    public ");
            if (!method.typeParameters().isEmpty()) {
                source.append(method.typeParameters()).append(' ');
            }
            source.append(method.returnType()).append(' ').append(method.name()).append('(');
            for (int i = 0; i < method.parameterTypes().size(); i++) {
                if (i > 0) {
                    source.append(", ");
                }
                source.append(method.parameterTypes().get(i)).append(' ').append(method.parameterNames().get(i));
            }
            source.append(')');
            if (!method.thrownTypes().isEmpty()) {
                source.append(" throws ").append(String.join(", ", method.thrownTypes()));
            }
            source.append(" {\n");
            source.append("        try (var ").append(scopeVariable).append(" = ").append(contextField)
                    .append(".enter()) {\n");
            source.append("            ");
            if (!method.returnType().equals("void")) {
                source.append("return ");
            }
            source.append("((").append(method.castInterface()).append(") ").append(instanceField).append(").")
                    .append(method.name()).append('(');
            source.append(String.join(", ", method.parameterNames()));
            source.append(");\n");
            source.append("        }\n");
            source.append("    }\n");
        }
        // The Object methods reach the instance without the context, as the reflective fallback does.
        source.append("\n    @Override\n");
        source.append("    public boolean equals(Object obj) {\n");
        source.append("        return ").append(instanceField).append(".equals(obj);\n");
        source.append("    }\n");
        source.append("\n    @Override\n");
        source.append("    public int hashCode() {\n");
        source.append("        return ").append(instanceField).append(".hashCode();\n");
        source.append("    }\n");
        source.append("\n    @Override\n");
        source.append("    public String toString() {\n");
        source.append("        return ").append(instanceField).append(".toString();\n");
        source.append("    }\n");
        source.append("\n    @Override\n");
        source.append("    public java.util.Map<String, String> executionProperties() {\n");
        source.append("        return ").append(contextField).append(".executionProperties();\n");
        source.append("    }\n");
        source.append("}\n");
        return source.toString();
    }

    /** The source of the {@code ContextualProxyProvider} of a package. */
    static String provider(String packageName, List<ProviderEntry> entries) {
        StringBuilder source = new StringBuilder();
        if (!packageName.isEmpty()) {
            source.append("package ").append(packageName).append(";\n\n");
        }
        source.append("public final class _HuygensContextualProxies")
                .append(" implements io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider {\n\n");
        source.append("    @Override\n");
        source.append("    public Object create(java.util.List<Class<?>> interfaces, Object instance,\n");
        source.append("            io.vidocq.jakartaee.huygens.core.spi.ContextRunner context) {\n");
        for (ProviderEntry entry : entries) {
            source.append("        if (interfaces.equals(java.util.List.<Class<?>>of(");
            for (int i = 0; i < entry.interfaces().size(); i++) {
                if (i > 0) {
                    source.append(", ");
                }
                source.append(entry.interfaces().get(i)).append(".class");
            }
            source.append("))) {\n");
            source.append("            return new ").append(entry.proxyClass()).append("(instance, context);\n");
            source.append("        }\n");
        }
        source.append("        return null;\n");
        source.append("    }\n");
        source.append("}\n");
        return source.toString();
    }

    /**
     * All the instance methods of the interfaces, inherited ones and default ones
     * included, each with the signature it has in the first interface of the list
     * that declares it. When a sub-interface overrides a collected method, its own
     * method wins, whichever of the two the walk saw first. The methods of a generic
     * interface are erased: the generated class implements that interface raw. The
     * problem is set when no proxy can be generated for the list.
     */
    private MethodSet methodSet(List<TypeElement> interfaces) {
        MethodCollector collector = new MethodCollector();
        for (TypeElement interfaceType : interfaces) {
            collector.collect(interfaceType, interfaceType, !interfaceType.getTypeParameters().isEmpty(),
                    new HashSet<>());
        }
        return new MethodSet(collector.bySignature.values().stream().map(Collected::model).toList(),
                collector.problem);
    }

    /** Collects the methods of one proxy, stopping at the first problem. */
    private final class MethodCollector {

        private final Map<String, Collected> bySignature = new LinkedHashMap<>();
        private String problem;

        private void collect(TypeElement current, TypeElement listInterface, boolean erase, Set<TypeElement> seen) {
            if (problem != null || !seen.add(current)) {
                return;
            }
            for (Element member : current.getEnclosedElements()) {
                if (member.getKind() != ElementKind.METHOD) {
                    continue;
                }
                ExecutableElement method = (ExecutableElement) member;
                Set<Modifier> modifiers = method.getModifiers();
                if (modifiers.contains(Modifier.STATIC) || modifiers.contains(Modifier.PRIVATE)) {
                    continue;
                }
                if (method.getSimpleName().contentEquals("executionProperties") && method.getParameters().isEmpty()) {
                    // Clashes with the executionProperties() that ContextualProxyInfo requires.
                    problem = listInterface.getQualifiedName() + " declares a method executionProperties()";
                    return;
                }
                ExecutableType executable =
                        (ExecutableType) types.asMemberOf((DeclaredType) listInterface.asType(), method);
                String signature = signatureKey(method.getSimpleName().toString(), executable);
                if (objectMethods.contains(signature)) {
                    continue;
                }
                MethodModel model = model(listInterface, method, executable, erase);
                Collected existing = bySignature.get(signature);
                if (existing != null) {
                    if (!sameSignature(existing.model(), model)) {
                        if (isSubInterface(current, existing.declaring())) {
                            // The method of a sub-interface overrides the collected one:
                            // it wins, whichever of the two the walk saw first.
                            bySignature.put(signature, new Collected(model, current));
                        } else if (!isSubInterface(existing.declaring(), current)) {
                            // Unrelated interfaces: no override hides the clash.
                            problem = "conflicting methods " + signature + " in "
                                    + listInterface.getQualifiedName();
                        }
                        // Otherwise the collected method is the one of a sub-interface:
                        // the new method is the overridden one, it is ignored.
                    }
                    continue;
                }
                bySignature.put(signature, new Collected(model, current));
            }
            if (problem != null) {
                return;
            }
            for (TypeMirror superInterface : current.getInterfaces()) {
                if (types.asElement(superInterface) instanceof TypeElement superType) {
                    collect(superType, listInterface, erase, seen);
                }
            }
        }

        /** Whether first is second or one of its sub-interfaces. */
        private boolean isSubInterface(TypeElement first, TypeElement second) {
            return types.isSubtype(types.erasure(first.asType()), types.erasure(second.asType()));
        }
    }

    /** A generated identifier that no parameter of the proxy uses. */
    private static String freshName(String base, Set<String> parameterNames) {
        String name = base;
        while (parameterNames.contains(name)) {
            name += "_";
        }
        return name;
    }

    /** Whether two collected methods have the same signature, so one implementation covers both. */
    private static boolean sameSignature(MethodModel a, MethodModel b) {
        return a.returnType().equals(b.returnType()) && a.parameterTypes().equals(b.parameterTypes())
                && a.thrownTypes().equals(b.thrownTypes());
    }

    private MethodModel model(TypeElement castInterface, ExecutableElement method, ExecutableType executable,
            boolean erase) {
        List<? extends TypeMirror> parameterTypes = executable.getParameterTypes();
        List<? extends VariableElement> parameters = method.getParameters();
        List<String> typeNames = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (int i = 0; i < parameterTypes.size(); i++) {
            TypeMirror type = erase ? types.erasure(parameterTypes.get(i)) : parameterTypes.get(i);
            typeNames.add(type.toString());
            String name = i < parameters.size() ? parameters.get(i).getSimpleName().toString() : "";
            if (!SourceVersion.isName(name) || used.contains(name)) {
                name = "p" + i;
                while (used.contains(name)) {
                    name += "_";
                }
            }
            used.add(name);
            names.add(name);
        }
        List<String> thrown = new ArrayList<>();
        for (TypeMirror thrownType : executable.getThrownTypes()) {
            thrown.add((erase ? types.erasure(thrownType) : thrownType).toString());
        }
        TypeMirror returnType = executable.getReturnType();
        return new MethodModel(castInterface.getQualifiedName().toString(), erase ? "" : typeParameters(method),
                (erase ? types.erasure(returnType) : returnType).toString(), method.getSimpleName().toString(),
                typeNames, names, thrown);
    }

    private String typeParameters(ExecutableElement method) {
        if (method.getTypeParameters().isEmpty()) {
            return "";
        }
        StringBuilder declaration = new StringBuilder("<");
        boolean first = true;
        for (TypeParameterElement parameter : method.getTypeParameters()) {
            if (!first) {
                declaration.append(", ");
            }
            first = false;
            declaration.append(parameter.getSimpleName());
            List<? extends TypeMirror> bounds = parameter.getBounds();
            if (bounds.size() != 1 || !bounds.get(0).toString().equals("java.lang.Object")) {
                declaration.append(" extends ");
                for (int i = 0; i < bounds.size(); i++) {
                    if (i > 0) {
                        declaration.append(" & ");
                    }
                    declaration.append(bounds.get(i));
                }
            }
        }
        return declaration.append('>').toString();
    }

    /** The erased signature of a method as it appears in the list interface. */
    private String signatureKey(String name, ExecutableType executable) {
        StringBuilder signature = new StringBuilder(name).append('(');
        for (TypeMirror parameter : executable.getParameterTypes()) {
            signature.append(types.erasure(parameter));
        }
        return signature.append(')').toString();
    }

    /** The erased signature of a method as declared, for the methods of Object. */
    private String signatureKey(ExecutableElement method) {
        StringBuilder signature = new StringBuilder(method.getSimpleName()).append('(');
        for (VariableElement parameter : method.getParameters()) {
            signature.append(types.erasure(parameter.asType()));
        }
        return signature.append(')').toString();
    }
}

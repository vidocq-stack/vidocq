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

    private static final String COMMA = ", ";
    private static final String OVERRIDE_ANNOTATION = "\n    @Override\n";
    private static final String METHOD_CLOSE = "    }\n";
    private static final String RETURN_STATEMENT = "        return ";
    private static final String PACKAGE_END = ";\n\n";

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
        appendPackage(source, packageName);
        appendClassDeclaration(source, className, interfaces);
        appendFields(source, instanceField, contextField);
        appendConstructor(source, className, instanceField, contextField);
        for (MethodModel method : methods) {
            appendForwardingMethod(source, method, instanceField, contextField, scopeVariable);
        }
        appendObjectMethods(source, instanceField);
        appendExecutionProperties(source, contextField);
        source.append("}\n");
        return source.toString();
    }

    private static void appendPackage(StringBuilder source, String packageName) {
        if (!packageName.isEmpty()) {
            source.append("package ").append(packageName).append(PACKAGE_END);
        }
    }

    private static void appendClassDeclaration(StringBuilder source, String className,
            List<TypeElement> interfaces) {
        source.append("public final class ").append(className).append(" implements ");
        for (int i = 0; i < interfaces.size(); i++) {
            if (i > 0) {
                source.append(COMMA);
            }
            source.append(interfaces.get(i).getQualifiedName());
        }
        source.append(COMMA).append("io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo {\n\n");
    }

    private static void appendFields(StringBuilder source, String instanceField, String contextField) {
        source.append("    private final Object ").append(instanceField).append(";\n");
        source.append("    private final io.vidocq.jakartaee.huygens.core.spi.ContextRunner ")
                .append(contextField).append(PACKAGE_END);
    }

    private static void appendConstructor(StringBuilder source, String className, String instanceField,
            String contextField) {
        source.append("    public ").append(className).append("(Object ").append(instanceField)
                .append(COMMA).append("io.vidocq.jakartaee.huygens.core.spi.ContextRunner ").append(contextField)
                .append(") {\n");
        source.append("        this.").append(instanceField).append(" = ").append(instanceField).append(";\n");
        source.append("        this.").append(contextField).append(" = ").append(contextField).append(";\n");
        source.append(METHOD_CLOSE);
    }

    private static void appendForwardingMethod(StringBuilder source, MethodModel method, String instanceField,
            String contextField, String scopeVariable) {
        source.append(OVERRIDE_ANNOTATION);
        source.append("    public ");
        if (!method.typeParameters().isEmpty()) {
            source.append(method.typeParameters()).append(' ');
        }
        source.append(method.returnType()).append(' ').append(method.name()).append('(');
        appendParameters(source, method);
        source.append(')');
        if (!method.thrownTypes().isEmpty()) {
            source.append(" throws ").append(String.join(COMMA, method.thrownTypes()));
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
        source.append(String.join(COMMA, method.parameterNames()));
        source.append(");\n");
        source.append("        }\n");
        source.append(METHOD_CLOSE);
    }

    private static void appendParameters(StringBuilder source, MethodModel method) {
        for (int i = 0; i < method.parameterTypes().size(); i++) {
            if (i > 0) {
                source.append(COMMA);
            }
            source.append(method.parameterTypes().get(i)).append(' ').append(method.parameterNames().get(i));
        }
    }

    private static void appendObjectMethods(StringBuilder source, String instanceField) {
        // The Object methods reach the instance without the context, as the reflective fallback does.
        source.append(OVERRIDE_ANNOTATION);
        source.append("    public boolean equals(Object obj) {\n");
        source.append(RETURN_STATEMENT).append(instanceField).append(".equals(obj);\n");
        source.append(METHOD_CLOSE);
        source.append(OVERRIDE_ANNOTATION);
        source.append("    public int hashCode() {\n");
        source.append(RETURN_STATEMENT).append(instanceField).append(".hashCode();\n");
        source.append(METHOD_CLOSE);
        source.append(OVERRIDE_ANNOTATION);
        source.append("    public String toString() {\n");
        source.append(RETURN_STATEMENT).append(instanceField).append(".toString();\n");
        source.append(METHOD_CLOSE);
    }

    private static void appendExecutionProperties(StringBuilder source, String contextField) {
        source.append(OVERRIDE_ANNOTATION);
        source.append("    public java.util.Map<String, String> executionProperties() {\n");
        source.append(RETURN_STATEMENT).append(contextField).append(".executionProperties();\n");
        source.append(METHOD_CLOSE);
    }

    /** The source of the {@code ContextualProxyProvider} of a package. */
    static String provider(String packageName, List<ProviderEntry> entries) {
        StringBuilder source = new StringBuilder();
        appendPackage(source, packageName);
        source.append("public final class _HuygensContextualProxies")
                .append(" implements io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider {\n\n");
        source.append("    @Override\n");
        source.append("    public Object create(java.util.List<Class<?>> interfaces, Object instance,\n");
        source.append("            io.vidocq.jakartaee.huygens.core.spi.ContextRunner context) {\n");
        for (ProviderEntry entry : entries) {
            appendProviderEntry(source, entry);
        }
        source.append("        return null;\n");
        source.append(METHOD_CLOSE);
        source.append("}\n");
        return source.toString();
    }

    private static void appendProviderEntry(StringBuilder source, ProviderEntry entry) {
        source.append("        if (interfaces.equals(java.util.List.<Class<?>>of(");
        for (int i = 0; i < entry.interfaces().size(); i++) {
            if (i > 0) {
                source.append(COMMA);
            }
            source.append(entry.interfaces().get(i)).append(".class");
        }
        source.append("))) {\n");
        source.append("            return new ").append(entry.proxyClass()).append("(instance, context);\n");
        source.append("        }\n");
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
                if (member.getKind() == ElementKind.METHOD
                        && !collectMember((ExecutableElement) member, current, listInterface, erase)) {
                    return;
                }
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

        /** Returns false when the collection must stop entirely (an executionProperties clash). */
        private boolean collectMember(ExecutableElement method, TypeElement current, TypeElement listInterface,
                boolean erase) {
            Set<Modifier> modifiers = method.getModifiers();
            if (modifiers.contains(Modifier.STATIC) || modifiers.contains(Modifier.PRIVATE)) {
                return true;
            }
            if (method.getSimpleName().contentEquals("executionProperties") && method.getParameters().isEmpty()) {
                // Clashes with the executionProperties() that ContextualProxyInfo requires.
                problem = listInterface.getQualifiedName() + " declares a method executionProperties()";
                return false;
            }
            ExecutableType executable =
                    (ExecutableType) types.asMemberOf((DeclaredType) listInterface.asType(), method);
            String signature = signatureKey(method.getSimpleName().toString(), executable);
            if (objectMethods.contains(signature)) {
                return true;
            }
            MethodModel model = model(listInterface, method, executable, erase);
            Collected existing = bySignature.get(signature);
            if (existing != null) {
                resolveConflict(signature, model, current, existing, listInterface);
                return true;
            }
            bySignature.put(signature, new Collected(model, current));
            return true;
        }

        private void resolveConflict(String signature, MethodModel model, TypeElement current, Collected existing,
                TypeElement listInterface) {
            if (sameSignature(existing.model(), model)) {
                return;
            }
            if (isSubInterface(current, existing.declaring())) {
                // The method of a sub-interface overrides the collected one:
                // it wins, whichever of the two the walk saw first.
                bySignature.put(signature, new Collected(model, current));
            } else if (!isSubInterface(existing.declaring(), current)) {
                // Unrelated interfaces: no override hides the clash.
                problem = "conflicting methods " + signature + " in " + listInterface.getQualifiedName();
            }
            // Otherwise the collected method is the one of a sub-interface:
            // the new method is the overridden one, it is ignored.
        }

        /** Whether first is second or one of its sub-interfaces. */
        private boolean isSubInterface(TypeElement first, TypeElement second) {
            return types.isSubtype(types.erasure(first.asType()), types.erasure(second.asType()));
        }

        private MethodModel model(TypeElement castInterface, ExecutableElement method, ExecutableType executable,
                boolean erase) {
            List<String> typeNames = new ArrayList<>();
            List<String> names = new ArrayList<>();
            collectParameters(executable, method, erase, typeNames, names);
            List<String> thrown = collectThrown(executable, erase);
            TypeMirror returnType = executable.getReturnType();
            return new MethodModel(castInterface.getQualifiedName().toString(), erase ? "" : typeParameters(method),
                    (erase ? types.erasure(returnType) : returnType).toString(), method.getSimpleName().toString(),
                    typeNames, names, thrown);
        }

        private void collectParameters(ExecutableType executable, ExecutableElement method, boolean erase,
                List<String> typeNames, List<String> names) {
            List<? extends TypeMirror> parameterTypes = executable.getParameterTypes();
            List<? extends VariableElement> parameters = method.getParameters();
            Set<String> used = new HashSet<>();
            for (int i = 0; i < parameterTypes.size(); i++) {
                TypeMirror type = erase ? types.erasure(parameterTypes.get(i)) : parameterTypes.get(i);
                typeNames.add(type.toString());
                String name = parameterName(parameters, i, used);
                used.add(name);
                names.add(name);
            }
        }

        private String parameterName(List<? extends VariableElement> parameters, int i, Set<String> used) {
            String name = i < parameters.size() ? parameters.get(i).getSimpleName().toString() : "";
            if (!SourceVersion.isName(name) || used.contains(name)) {
                name = freshParameterName(i, used);
            }
            return name;
        }

        private static String freshParameterName(int i, Set<String> used) {
            StringBuilder name = new StringBuilder("p").append(i);
            while (used.contains(name.toString())) {
                name.append("_");
            }
            return name.toString();
        }

        private List<String> collectThrown(ExecutableType executable, boolean erase) {
            List<String> thrown = new ArrayList<>();
            for (TypeMirror thrownType : executable.getThrownTypes()) {
                thrown.add((erase ? types.erasure(thrownType) : thrownType).toString());
            }
            return thrown;
        }

        /** The erased signature of a method as it appears in the list interface. */
        private String signatureKey(String name, ExecutableType executable) {
            StringBuilder signature = new StringBuilder(name).append('(');
            for (TypeMirror parameter : executable.getParameterTypes()) {
                signature.append(types.erasure(parameter));
            }
            return signature.append(')').toString();
        }

        private String typeParameters(ExecutableElement method) {
            if (method.getTypeParameters().isEmpty()) {
                return "";
            }
            StringBuilder declaration = new StringBuilder("<");
            boolean first = true;
            for (TypeParameterElement parameter : method.getTypeParameters()) {
                if (!first) {
                    declaration.append(COMMA);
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
    }

    /** A generated identifier that no parameter of the proxy uses. */
    private static String freshName(String base, Set<String> parameterNames) {
        StringBuilder name = new StringBuilder(base);
        while (parameterNames.contains(name.toString())) {
            name.append("_");
        }
        return name.toString();
    }

    /** Whether two collected methods have the same signature, so one implementation covers both. */
    private static boolean sameSignature(MethodModel a, MethodModel b) {
        return a.returnType().equals(b.returnType()) && a.parameterTypes().equals(b.parameterTypes())
                && a.thrownTypes().equals(b.thrownTypes());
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

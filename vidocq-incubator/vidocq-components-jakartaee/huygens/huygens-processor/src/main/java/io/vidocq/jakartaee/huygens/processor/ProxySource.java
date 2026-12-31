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

    /** The source of the proxy class of one interface list. */
    String proxy(String packageName, String className, List<TypeElement> interfaces) {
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
        source.append("    private final Object instance;\n");
        source.append("    private final io.vidocq.jakartaee.huygens.core.spi.ContextRunner context;\n\n");
        source.append("    public ").append(className)
                .append("(Object instance, io.vidocq.jakartaee.huygens.core.spi.ContextRunner context) {\n");
        source.append("        this.instance = instance;\n");
        source.append("        this.context = context;\n");
        source.append("    }\n");
        for (MethodModel method : methodsOf(interfaces)) {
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
            source.append("        try (var scope = context.enter()) {\n");
            source.append("            ");
            if (!method.returnType().equals("void")) {
                source.append("return ");
            }
            source.append("((").append(method.castInterface()).append(") instance).")
                    .append(method.name()).append('(');
            source.append(String.join(", ", method.parameterNames()));
            source.append(");\n");
            source.append("        }\n");
            source.append("    }\n");
        }
        source.append("\n    @Override\n");
        source.append("    public java.util.Map<String, String> executionProperties() {\n");
        source.append("        return context.executionProperties();\n");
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
     * that declares it.
     */
    private List<MethodModel> methodsOf(List<TypeElement> interfaces) {
        Map<String, MethodModel> bySignature = new LinkedHashMap<>();
        for (TypeElement interfaceType : interfaces) {
            collect(interfaceType, interfaceType, new HashSet<>(), bySignature);
        }
        return List.copyOf(bySignature.values());
    }

    private void collect(TypeElement current, TypeElement listInterface, Set<TypeElement> seen,
            Map<String, MethodModel> methods) {
        if (!seen.add(current)) {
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
            String signature = signatureKey(method);
            if (objectMethods.contains(signature) || methods.containsKey(signature)) {
                continue;
            }
            ExecutableType executable = (ExecutableType) types.asMemberOf((DeclaredType) listInterface.asType(), method);
            methods.put(signature, model(listInterface, method, executable));
        }
        for (TypeMirror superInterface : current.getInterfaces()) {
            if (types.asElement(superInterface) instanceof TypeElement superType) {
                collect(superType, listInterface, seen, methods);
            }
        }
    }

    private MethodModel model(TypeElement castInterface, ExecutableElement method, ExecutableType executable) {
        List<? extends TypeMirror> parameterTypes = executable.getParameterTypes();
        List<? extends VariableElement> parameters = method.getParameters();
        List<String> typeNames = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < parameterTypes.size(); i++) {
            typeNames.add(parameterTypes.get(i).toString());
            String name = i < parameters.size() ? parameters.get(i).getSimpleName().toString() : "";
            names.add(SourceVersion.isName(name) ? name : "p" + i);
        }
        List<String> thrown = new ArrayList<>();
        for (TypeMirror thrownType : executable.getThrownTypes()) {
            thrown.add(thrownType.toString());
        }
        return new MethodModel(castInterface.getQualifiedName().toString(), typeParameters(method),
                executable.getReturnType().toString(), method.getSimpleName().toString(), typeNames, names, thrown);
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

    private String signatureKey(ExecutableElement method) {
        StringBuilder signature = new StringBuilder(method.getSimpleName()).append('(');
        for (VariableElement parameter : method.getParameters()) {
            signature.append(types.erasure(parameter.asType()));
        }
        return signature.append(')').toString();
    }
}

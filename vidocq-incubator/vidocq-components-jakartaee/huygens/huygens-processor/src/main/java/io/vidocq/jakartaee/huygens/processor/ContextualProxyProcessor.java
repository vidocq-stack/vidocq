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

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.ProvidesTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;

/**
 * The annotation processor of the Huygens brick: it reads the
 * {@code createContextualProxy} call sites and generates, for each distinct
 * interface list, the contextual proxy class of the package of the first call
 * site, plus the {@code ContextualProxyProvider} of each package. In a named
 * module, it prints the {@code provides} line to add to the module descriptor
 * when the descriptor lacks it. The core SPI types are named as strings only:
 * this module does not require the core.
 */
@SupportedAnnotationTypes("*")
public class ContextualProxyProcessor extends AbstractProcessor {

    private static final String CONTEXT_SERVICE = "jakarta.enterprise.concurrent.ContextService";
    private static final String PROVIDER_SERVICE = "io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider";
    private static final String CREATE_CONTEXTUAL_PROXY = "createContextualProxy";
    private static final String CLASS = "class";
    private static final String JAVA_LANG_CLASS = "java.lang.Class";
    private static final String JAVA_LANG_CLASS_ARRAY = "java.lang.Class[]";

    private Trees trees;
    private Elements elements;
    private Types types;

    /** The distinct interface lists found, in encounter order, with the package of the first call site. */
    private final Map<List<String>, Registration> registrations = new LinkedHashMap<>();
    /** The interface lists of the call sites of each package. */
    private final Map<String, LinkedHashSet<List<String>>> listsByPackage = new LinkedHashMap<>();
    /** The class literals that could not be resolved, to warn about when the processing is over. */
    private final Set<Unresolved> unresolved = new LinkedHashSet<>();
    /** The {@code provides} directives of the module descriptor, by service name. */
    private final Map<String, Set<String>> provides = new LinkedHashMap<>();
    /** The providers generated, to check the module descriptor at the end. */
    private final List<String> generatedProviders = new ArrayList<>();

    private boolean moduleMode;
    private boolean generated;

    /** An interface list and the package of the first call site that uses it. */
    private record Registration(String packageName, List<TypeElement> interfaces) {
    }

    /** A class literal that could not be resolved, as written at the call site. */
    private record Unresolved(String name, String packageName) {
    }

    /** The name and path of the method select of a call site. */
    private record SelectInfo(String name, TreePath selectPath) {
    }

    @Override
    public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        this.trees = Trees.instance(processingEnv);
        this.elements = processingEnv.getElementUtils();
        this.types = processingEnv.getTypeUtils();
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (roundEnv.processingOver()) {
            reportUnresolved();
            reportModuleDescriptor();
        } else {
            scan(roundEnv);
            if (!generated && !registrations.isEmpty()) {
                generate();
            }
        }
        return false;
    }

    // --- scanning ------------------------------------------------------------

    private void scan(RoundEnvironment roundEnv) {
        for (Element root : roundEnv.getRootElements()) {
            if (root.getKind() == ElementKind.MODULE) {
                moduleMode = true;
                scanModuleDescriptor(root);
            } else {
                scanRoot(root);
            }
        }
    }

    private void scanRoot(Element root) {
        TreePath path = trees.getPath(root);
        if (path == null) {
            return;
        }
        CompilationUnitTree unit = path.getCompilationUnit();
        String packageName = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                callSite(node, getCurrentPath(), packageName);
                return super.visitMethodInvocation(node, unused);
            }
        }.scan(path, null);
    }

    /** Reads the {@code provides} directives of the module descriptor. */
    private void scanModuleDescriptor(Element module) {
        TreePath path = trees.getPath(module);
        if (path == null) {
            return;
        }
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitProvides(ProvidesTree node, Void unused) {
                Set<String> implementations =
                        provides.computeIfAbsent(node.getServiceName().toString(), key -> new LinkedHashSet<>());
                for (ExpressionTree implementation : node.getImplementationNames()) {
                    implementations.add(implementation.toString());
                }
                return null;
            }
        }.scan(path.getCompilationUnit(), null);
    }

    /** Reads one {@code createContextualProxy} call and registers its interface list. */
    private void callSite(MethodInvocationTree node, TreePath invocationPath, String packageName) {
        SelectInfo selectInfo = selectInfo(node.getMethodSelect(), invocationPath);
        if (selectInfo == null || !selectInfo.name().contentEquals(CREATE_CONTEXTUAL_PROXY)) {
            return;
        }
        if (!(trees.getElement(selectInfo.selectPath()) instanceof ExecutableElement method)
                || !isContextServiceMethod(method)) {
            return;
        }
        Integer interfaceParameter = findInterfaceParameter(method);
        if (interfaceParameter == null) {
            return;
        }
        List<? extends ExpressionTree> interfaceArguments = interfaceArguments(node, method, interfaceParameter);
        if (interfaceArguments == null || interfaceArguments.isEmpty()) {
            return;
        }
        List<TypeElement> resolved = resolveInterfaces(interfaceArguments, invocationPath, packageName);
        if (resolved == null) {
            return;
        }
        List<String> names = resolved.stream().map(type -> type.getQualifiedName().toString()).toList();
        registrations.computeIfAbsent(names, key -> new Registration(packageName, resolved));
        listsByPackage.computeIfAbsent(packageName, key -> new LinkedHashSet<>()).add(names);
    }

    private static SelectInfo selectInfo(ExpressionTree select, TreePath invocationPath) {
        return switch (select) {
            case MemberSelectTree memberSelect -> new SelectInfo(memberSelect.getIdentifier().toString(),
                    new TreePath(invocationPath, memberSelect));
            case IdentifierTree identifier -> new SelectInfo(identifier.getName().toString(),
                    new TreePath(invocationPath, identifier));
            default -> null;
        };
    }

    /** The index of the last parameter of type Class or Class[], or null when there is none. */
    private Integer findInterfaceParameter(ExecutableElement method) {
        List<? extends VariableElement> parameters = method.getParameters();
        Integer result = null;
        for (int i = 0; i < parameters.size(); i++) {
            String erased = types.erasure(parameters.get(i).asType()).toString();
            if (erased.equals(JAVA_LANG_CLASS) || erased.equals(JAVA_LANG_CLASS_ARRAY)) {
                result = i;
            }
        }
        return result;
    }

    /** The actual arguments of the interface parameter, or null for an erroneous call. */
    private List<? extends ExpressionTree> interfaceArguments(MethodInvocationTree node, ExecutableElement method,
            int interfaceParameter) {
        List<? extends VariableElement> parameters = method.getParameters();
        List<? extends ExpressionTree> arguments = node.getArguments();
        boolean varArgs = method.isVarArgs() && interfaceParameter == parameters.size() - 1;
        if ((!varArgs && arguments.size() != parameters.size())
                || (varArgs && arguments.size() < parameters.size() - 1)) {
            return null; // An erroneous call: javac reports it.
        }
        return varArgs
                ? arguments.subList(interfaceParameter, arguments.size())
                : List.of(arguments.get(interfaceParameter));
    }

    /** Resolves the interface class literals, or null when any of them cannot be proxied. */
    private List<TypeElement> resolveInterfaces(List<? extends ExpressionTree> interfaceArguments,
            TreePath invocationPath, String packageName) {
        List<TypeElement> resolved = new ArrayList<>();
        for (ExpressionTree argument : interfaceArguments) {
            TypeElement interfaceType = resolveInterface(argument, invocationPath, packageName);
            if (interfaceType == null) {
                return null;
            }
            resolved.add(interfaceType);
        }
        return resolved;
    }

    private TypeElement resolveInterface(ExpressionTree argument, TreePath invocationPath, String packageName) {
        if (!(argument instanceof MemberSelectTree literal) || !literal.getIdentifier().contentEquals(CLASS)) {
            // A variable or any other expression: no proxy is generated, and no warning either.
            return null;
        }
        TreePath typePath = new TreePath(new TreePath(invocationPath, argument), literal.getExpression());
        Element typeElement = trees.getElement(typePath);
        TypeMirror type = trees.getTypeMirror(typePath);
        if (typeElement == null || (type != null && type.getKind() == TypeKind.ERROR)) {
            // Warned when the processing is over: the class may still be generated by then.
            unresolved.add(new Unresolved(literal.getExpression().toString(), packageName));
            return null;
        }
        if (!(typeElement instanceof TypeElement interfaceType)
                || interfaceType.getKind() != ElementKind.INTERFACE) {
            return null;
        }
        if (!isAccessible(interfaceType, packageName)) {
            // Left to the reflective fallback, without a warning.
            return null;
        }
        return interfaceType;
    }

    /** Whether the method belongs to the ContextService API or to one of its implementations. */
    private boolean isContextServiceMethod(ExecutableElement method) {
        if (!(method.getEnclosingElement() instanceof TypeElement owner)) {
            return false;
        }
        TypeElement contextService = elements.getTypeElement(CONTEXT_SERVICE);
        if (contextService == null) {
            return true; // The API is not readable: trust the name.
        }
        return types.isSubtype(types.erasure(owner.asType()), types.erasure(contextService.asType()));
    }

    /** Whether the type is accessible from the package of the call site. */
    private boolean isAccessible(TypeElement type, String packageName) {
        for (Element current = type; current instanceof TypeElement enclosing;
                current = enclosing.getEnclosingElement()) {
            if (!enclosing.getModifiers().contains(Modifier.PUBLIC)
                    && !elements.getPackageOf(enclosing).getQualifiedName().contentEquals(packageName)) {
                return false;
            }
        }
        return true;
    }

    // --- generation ----------------------------------------------------------

    private void generate() {
        ProxySource sources = new ProxySource(processingEnv);
        Map<String, Integer> counters = new HashMap<>();
        Map<List<String>, String> proxyByList = new LinkedHashMap<>();
        generateProxies(sources, counters, proxyByList);
        generateProviders(proxyByList);
        if (!moduleMode && !generatedProviders.isEmpty()) {
            // A named module uses the provides directive of its descriptor, not a services file.
            writeServices();
        }
        generated = true;
    }

    private void generateProxies(ProxySource sources, Map<String, Integer> counters,
            Map<List<String>, String> proxyByList) {
        for (Map.Entry<List<String>, Registration> entry : registrations.entrySet()) {
            Registration registration = entry.getValue();
            String reason = sources.unsupportedReason(registration.interfaces());
            if (reason != null) {
                // The build must not break: no proxy is generated for this call,
                // the reflective fallback of the runtime serves it.
                warning("No contextual proxy is generated for " + entry.getKey() + ": " + reason
                        + "; the reflective fallback will be used at runtime");
                continue;
            }
            String packageName = registration.packageName();
            int index = counters.merge(packageName, 1, Integer::sum) - 1;
            String simpleName = "_HuygensContextualProxy" + index;
            String qualifiedName = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
            proxyByList.put(entry.getKey(), qualifiedName);
            write(qualifiedName, sources.proxy(packageName, simpleName, registration.interfaces()));
        }
    }

    private void generateProviders(Map<List<String>, String> proxyByList) {
        for (Map.Entry<String, LinkedHashSet<List<String>>> entry : listsByPackage.entrySet()) {
            String packageName = entry.getKey();
            List<ProxySource.ProviderEntry> entries = new ArrayList<>();
            for (List<String> interfaces : entry.getValue()) {
                String proxyClass = proxyByList.get(interfaces);
                if (proxyClass != null) {
                    entries.add(new ProxySource.ProviderEntry(interfaces, proxyClass));
                }
            }
            if (entries.isEmpty()) {
                continue;
            }
            String providerName =
                    packageName.isEmpty() ? "_HuygensContextualProxies" : packageName + "._HuygensContextualProxies";
            write(providerName, ProxySource.provider(packageName, entries));
            generatedProviders.add(providerName);
        }
    }

    private void write(String qualifiedName, String source) {
        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedName);
            try (Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            error("Cannot generate " + qualifiedName + ": " + e.getMessage());
        }
    }

    private void writeServices() {
        try {
            FileObject resource = processingEnv.getFiler()
                    .createResource(StandardLocation.CLASS_OUTPUT, "", "META-INF/services/" + PROVIDER_SERVICE);
            try (Writer writer = resource.openWriter()) {
                for (String provider : generatedProviders) {
                    writer.write(provider);
                    writer.write('\n');
                }
            }
        } catch (IOException e) {
            error("Cannot write the services file: " + e.getMessage());
        }
    }

    // --- diagnostics at the end of the processing ----------------------------

    private void reportUnresolved() {
        for (Unresolved candidate : unresolved) {
            String qualified = candidate.name().indexOf('.') < 0 && !candidate.packageName().isEmpty()
                    ? candidate.packageName() + "." + candidate.name()
                    : candidate.name();
            if (elements.getTypeElement(candidate.name()) == null && elements.getTypeElement(qualified) == null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        "The interface " + candidate.name() + " of a createContextualProxy call cannot be resolved: "
                                + "no contextual proxy is generated for this call, "
                                + "the reflective fallback will be used at runtime");
            }
        }
    }

    private void reportModuleDescriptor() {
        if (!moduleMode) {
            return;
        }
        Set<String> implementations = provides.get(PROVIDER_SERVICE);
        for (String provider : generatedProviders) {
            if (implementations == null || !implementations.contains(provider)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                        "Add to the module descriptor: provides " + PROVIDER_SERVICE + " with " + provider + ";");
            }
        }
    }

    private void warning(String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, message);
    }

    private void error(String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message);
    }
}

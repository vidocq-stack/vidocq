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
package io.vidocq.microprofile.ravel.processor;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Generates, for an application, the code Ravel otherwise runs by reflection:
 * <ul>
 *   <li>for each {@code @ConfigProperties} class, a factory in the class's package that creates the instance and
 *       sets its fields (MicroProfile Config 3.1 §6.4), registered as {@code io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties};</li>
 *   <li>for the types injected with {@code @ConfigProperty} or held by a {@code @ConfigProperties} field, the
 *       implicit converter the specification picks (§5.2: {@code of(String)}, {@code valueOf(String)},
 *       {@code parse(CharSequence)}, a {@code String} constructor, an enum's {@code valueOf}), called directly and
 *       registered as {@code io.vidocq.microprofile.ravel.spi.GeneratedConverters}.</li>
 * </ul>
 * A class or a type the generated code cannot handle with plain calls is left to Ravel's reflective path.
 */
@SupportedAnnotationTypes({
        RavelProcessor.CONFIG_PROPERTIES,
        RavelProcessor.CONFIG_PROPERTY})
public final class RavelProcessor extends AbstractProcessor {

    static final String CONFIG_PROPERTIES = "org.eclipse.microprofile.config.inject.ConfigProperties";
    static final String CONFIG_PROPERTY = "org.eclipse.microprofile.config.inject.ConfigProperty";
    private static final String UNCONFIGURED_PREFIX = "org.eclipse.microprofile.config.inject.configproperties.unconfiguredprefix";
    private static final String UNCONFIGURED_VALUE = "org.eclipse.microprofile.config.configproperty.unconfigureddvalue";
    private static final String FACTORIES_SERVICE = "META-INF/services/io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties";
    private static final String CONVERTERS_SERVICE = "META-INF/services/io.vidocq.microprofile.ravel.spi.GeneratedConverters";
    private static final String CONVERTERS_CLASS = "_RavelConverters";
    private static final String FACTORY_SUFFIX = "$$RavelConfigProperties";
    /** A type of a {@code _RavelConverters} source: {@code case "<binary name>" ->}. */
    private static final Pattern CONVERTED = Pattern.compile("^ {12}case \"([^\"]+)\" ->", Pattern.MULTILINE);
    /**
     * Where {@code @Generated} would stand: the annotation lives in {@code java.compiler}, which an application
     * module would have to read only to compile the generated sources (Vidocq/vidocq#1241).
     */
    private static final String GENERATED_MARKER = "// @Generated(\"" + RavelProcessor.class.getName()
            + "\") commented to avoid require in module: the annotation lives in java.compiler\n";
    private static final String STRING = "java.lang.String";
    private static final String OPTIONAL = "java.util.Optional";
    private static final String LIST = "java.util.List";
    private static final String SET = "java.util.Set";
    private static final String DOT_CLASS = ".class)";
    private static final String MISSING_CALL = "missing(config, ";
    /** Generated where an optional member has a default value: whether the property is absent or empty. */
    private static final String MISSING_METHOD = """

                private static boolean missing(org.eclipse.microprofile.config.Config config, String key) {
                    String value = config.getConfigValue(key).getValue();
                    return value == null || value.isEmpty();
                }
            """;
    private static final String GET_OPTIONAL = "config.getOptionalValue(";

    /** Types Ravel converts with its built-in converters: no implicit converter is generated for them. */
    private static final Set<String> BUILT_IN = Set.of(
            STRING, "java.lang.Boolean", "java.lang.Integer", "java.lang.Long", "java.lang.Double",
            "java.lang.Float", "java.lang.Short", "java.lang.Byte", "java.lang.Character", "java.lang.Class",
            "java.lang.Object");

    private static final Set<String> WRAPPERS = Set.of(
            OPTIONAL, LIST, SET, "java.util.function.Supplier",
            "jakarta.inject.Provider");

    private final Set<String> factories = new LinkedHashSet<>();
    /**
     * The top-level types this compilation compiled, by binary name. An IDE compiles the changed sources only, over the
     * output of its previous build (BUG-20261222-57): what the previous build generated for the others still holds.
     */
    private final Set<String> compiled = new HashSet<>();
    private final Map<String, TypeElement> converterTypes = new TreeMap<>();
    private String converterPackage;

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (round.processingOver()) {
            writeConverters();
            writeServices();
            return false;
        }
        var elements = processingEnv.getElementUtils();
        ElementFilter.typesIn(round.getRootElements()).forEach(t -> compiled.add(elements.getBinaryName(t).toString()));
        processConfigProperties(round, elements.getTypeElement(CONFIG_PROPERTIES));
        processConfigProperty(round, elements.getTypeElement(CONFIG_PROPERTY));
        return false;
    }

    private void processConfigProperties(RoundEnvironment round, TypeElement annotation) {
        if (annotation == null) {
            return;
        }
        for (Element element : round.getElementsAnnotatedWith(annotation)) {
            if (element.getKind() != ElementKind.CLASS) {
                continue;
            }
            TypeElement type = (TypeElement) element;
            ElementFilter.fieldsIn(type.getEnclosedElements()).stream()
                    .filter(field -> !field.getModifiers().contains(Modifier.STATIC))
                    .forEach(field -> collectConverterType(field.asType(), type));
            generateFactory(type);
        }
    }

    private void processConfigProperty(RoundEnvironment round, TypeElement annotation) {
        if (annotation == null) {
            return;
        }
        for (Element element : round.getElementsAnnotatedWith(annotation)) {
            collectConverterType(element.asType(), element);
        }
    }

    // ---- @ConfigProperties factories ----

    private void generateFactory(TypeElement type) {
        String reason = unsupported(type);
        if (reason != null) {
            note(type, "Ravel: " + type.getQualifiedName() + " keeps the reflective @ConfigProperties path: " + reason);
            return;
        }
        String pkg = packageOf(type);
        String binary = processingEnv.getElementUtils().getBinaryName(type).toString();
        String simple = binary.substring(pkg.isEmpty() ? 0 : pkg.length() + 1).replace('$', '_') + FACTORY_SUFFIX;
        String source = type.getQualifiedName().toString();

        var fields = new StringBuilder();
        var handles = new StringBuilder();
        for (VariableElement field : ElementFilter.fieldsIn(type.getEnclosedElements())) {
            if (field.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            boolean viaHandle = field.getModifiers().contains(Modifier.PRIVATE);
            String name = field.getSimpleName().toString();
            if (viaHandle) {
                handles.append("    private static final java.lang.invoke.VarHandle ").append(name.toUpperCase(Locale.ROOT))
                        .append("_HANDLE = handle(\"").append(name).append("\", ")
                        .append(erasure(field.asType())).append(".class);\n");
            }
            fields.append(fieldCode(field, name, viaHandle));
        }

        String code = "package " + pkg + ";\n\n"
                + "/** Generated by Ravel's processor: fills {@link " + source + "} without reflection. */\n"
                + GENERATED_MARKER
                + "public final class " + simple + " implements io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties {\n\n"
                + handles
                + "\n    @Override\n    public String typeName() {\n        return \"" + binary + "\";\n    }\n\n"
                + "    @Override\n    public String classPrefix() {\n        return \"" + escape(classPrefix(type)) + "\";\n    }\n\n"
                + "    @Override\n    public Object create(String prefix, org.eclipse.microprofile.config.Config config) {\n"
                + "        " + source + " instance = new " + source + "();\n"
                + fields
                + "        return instance;\n    }\n\n"
                + "    private static String name(String prefix, String property) {\n"
                + "        return prefix.isEmpty() ? property : prefix + \".\" + property;\n    }\n"
                + (fields.indexOf(MISSING_CALL) < 0 ? "" : MISSING_METHOD)
                + (handles.isEmpty() ? "" : handleMethod(source))
                + "}\n";
        write(pkg.isEmpty() ? simple : pkg + "." + simple, code, type);
        factories.add(pkg.isEmpty() ? simple : pkg + "." + simple);
    }

    private static String handleMethod(String source) {
        return "\n    // The generated class lives in the application's module, which always opens its packages to itself:\n"
                + "    // its private fields are reachable without any opens directive.\n"
                + "    private static java.lang.invoke.VarHandle handle(String name, Class<?> type) {\n"
                + "        try {\n"
                + "            return java.lang.invoke.MethodHandles.privateLookupIn(" + source + ".class,\n"
                + "                    java.lang.invoke.MethodHandles.lookup()).findVarHandle(" + source + ".class, name, type);\n"
                + "        } catch (ReflectiveOperationException e) {\n"
                + "            throw new ExceptionInInitializerError(e);\n"
                + "        }\n    }\n";
    }

    /** Why the generated code cannot fill {@code type}, or {@code null}. */
    private String unsupported(TypeElement type) {
        if (type.getModifiers().contains(Modifier.ABSTRACT)) {
            return "abstract class";
        }
        if (type.getModifiers().contains(Modifier.PRIVATE)) {
            return "private class";
        }
        if (type.getNestingKind().isNested() && !type.getModifiers().contains(Modifier.STATIC)) {
            return "inner class";
        }
        if (!type.getTypeParameters().isEmpty()) {
            return "generic class";
        }
        boolean constructor = ElementFilter.constructorsIn(type.getEnclosedElements()).stream()
                .anyMatch(c -> c.getParameters().isEmpty() && !c.getModifiers().contains(Modifier.PRIVATE));
        if (!constructor) {
            return "no non-private no-argument constructor";
        }
        for (VariableElement field : ElementFilter.fieldsIn(type.getEnclosedElements())) {
            if (field.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            if (field.getModifiers().contains(Modifier.FINAL)) {
                return "final field " + field.getSimpleName();
            }
            if (containsTypeVariable(field.asType())) {
                return "field " + field.getSimpleName() + " of a type variable";
            }
        }
        return null;
    }

    private String fieldCode(VariableElement field, String fieldName, boolean viaHandle) {
        String property = fieldName;
        String defaultValue = null;
        var annotation = annotation(field, CONFIG_PROPERTY);
        if (annotation != null) {
            String declared = stringMember(annotation, "name");
            if (declared != null && !declared.isEmpty() && !UNCONFIGURED_VALUE.equals(declared)) {
                property = declared;
            }
            String value = stringMember(annotation, "defaultValue");
            if (value != null && !UNCONFIGURED_VALUE.equals(value)) {
                defaultValue = value;
            }
        }
        TypeMirror type = field.asType();
        String erasure = erasure(type);
        String key = "name(prefix, \"" + escape(property) + "\")";
        String lookup;
        switch (erasure) {
            case OPTIONAL -> lookup = optionalLookup(type, key, defaultValue);
            case "java.util.OptionalInt", "java.util.OptionalLong", "java.util.OptionalDouble" ->
                    lookup = primitiveOptionalLookup(erasure, key, defaultValue);
            default -> lookup = memberLookup(type, key, defaultValue);
        }
        String assign = viaHandle
                ? fieldName.toUpperCase(Locale.ROOT) + "_HANDLE.set(instance, (" + castType(type) + ") value)"
                : "instance." + fieldName + " = (" + castType(type) + ") value";
        return "        {\n"
                + "            java.util.Optional<?> found = " + lookup + ";\n"
                + (erasure.equals(OPTIONAL)
                    ? "            Object value = found;\n            " + assign + ";\n"
                    : "            if (found.isPresent()) {\n                Object value = found.get();\n                "
                        + assign + ";\n            }\n")
                + "        }\n";
    }

    /** The expression reading a member that is not optional, an {@code Optional} of what is found. */
    private String memberLookup(TypeMirror type, String key, String defaultValue) {
        String found = valueLookup(type, key);
        if (defaultValue == null) {
            return found;
        }
        String erasure = erasure(type);
        if (LIST.equals(erasure) || SET.equals(erasure)) {
            // A value converting to nothing does not bring the default back (ConfigProperty#defaultValue).
            return MISSING_CALL + key + ")\n                    ? " + defaultLookup(type, defaultValue)
                    + "\n                    : " + found;
        }
        return found + ".or(() -> " + defaultLookup(type, defaultValue) + ")";
    }

    /** The expression reading an {@code Optional} member; a raw {@code Optional} reads a {@code String}. */
    private String optionalLookup(TypeMirror type, String key, String defaultValue) {
        TypeMirror argument = typeArgument(type);
        String found = argument == null
                ? GET_OPTIONAL + key + ", String" + DOT_CLASS
                : valueLookup(argument, key);
        if (!appliesToOptional(defaultValue)) {
            return found;
        }
        String converted = argument == null ? defaultLookup("String", defaultValue) : defaultLookup(argument, defaultValue);
        return MISSING_CALL + key + ")\n                    ? " + converted + "\n                    : " + found;
    }

    /** The expression reading an {@code OptionalInt}, {@code OptionalLong} or {@code OptionalDouble} member. */
    private String primitiveOptionalLookup(String optional, String key, String defaultValue) {
        String boxed = switch (optional) {
            case "java.util.OptionalInt" -> "Integer";
            case "java.util.OptionalLong" -> "Long";
            default -> "Double";
        };
        String found = GET_OPTIONAL + key + ", " + boxed + DOT_CLASS;
        if (appliesToOptional(defaultValue)) {
            found = "(" + MISSING_CALL + key + ") ? " + defaultLookup(boxed, defaultValue) + " : " + found + ")";
        }
        return "java.util.Optional.of(" + found + ".map(" + optional + "::of).orElse(" + optional + ".empty()))";
    }

    /** An empty default is no default ({@code ConfigProperty#defaultValue}). */
    private static boolean appliesToOptional(String defaultValue) {
        return defaultValue != null && !defaultValue.isEmpty();
    }

    /** The expression converting {@code defaultValue} to {@code type}, an {@code Optional}. */
    private String defaultLookup(TypeMirror type, String defaultValue) {
        String erasure = erasure(type);
        TypeMirror element = typeArgument(type);
        if (element != null && (LIST.equals(erasure) || SET.equals(erasure))) {
            return defaultLookup(erasure(element) + "[]", defaultValue) + ".map(java.util.Arrays::asList).map("
                    + collectionClass(erasure) + "::new)";
        }
        return defaultLookup(erasure, defaultValue);
    }

    private static String defaultLookup(String typeName, String defaultValue) {
        return "config.getConverter(" + typeName + ".class).map(c -> c.convert(\"" + escape(defaultValue) + "\"))";
    }

    private static String collectionClass(String erasure) {
        return LIST.equals(erasure) ? "java.util.ArrayList" : "java.util.LinkedHashSet";
    }

    /**
     * The call reading the value of {@code key} as a {@code type}, an {@code Optional}: a list or a set is converted
     * element by element (MicroProfile Config 3.1 §5.4), any other type by its converter.
     */
    private String valueLookup(TypeMirror type, String key) {
        String erasure = erasure(type);
        TypeMirror element = typeArgument(type);
        if (element != null && (LIST.equals(erasure) || SET.equals(erasure))) {
            return "config.getOptionalValues(" + key + ", " + erasure(element) + DOT_CLASS + ".map("
                    + collectionClass(erasure) + "::new)";
        }
        return GET_OPTIONAL + key + ", " + erasure + DOT_CLASS;
    }

    private static TypeMirror typeArgument(TypeMirror type) {
        return type instanceof DeclaredType declared && declared.getTypeArguments().size() == 1
                ? declared.getTypeArguments().getFirst()
                : null;
    }

    private String classPrefix(TypeElement type) {
        var annotation = annotation(type, CONFIG_PROPERTIES);
        String prefix = annotation == null ? null : stringMember(annotation, "prefix");
        return prefix == null ? UNCONFIGURED_PREFIX : prefix;
    }

    // ---- implicit converters ----

    private void collectConverterType(TypeMirror type, Element origin) {
        TypeMirror target = unwrap(type);
        if (target == null || target.getKind() != TypeKind.DECLARED) {
            return;
        }
        TypeElement element = (TypeElement) ((DeclaredType) target).asElement();
        String name = element.getQualifiedName().toString();
        if (BUILT_IN.contains(name) || converterTypes.containsKey(name) || !element.getTypeParameters().isEmpty()) {
            return;
        }
        if (factoryCall(element) == null || !accessible(element)) {
            return;
        }
        converterTypes.put(name, element);
        if (converterPackage == null) {
            Element top = origin;
            while (top.getEnclosingElement() != null && top.getKind() != ElementKind.PACKAGE) {
                top = top.getEnclosingElement();
            }
            converterPackage = top.toString();
        }
    }

    private TypeMirror unwrap(TypeMirror type) {
        TypeMirror current = type;
        TypeMirror inner = unwrapOnce(current);
        while (inner != null) {
            current = inner;
            inner = unwrapOnce(current);
        }
        return current.getKind() == TypeKind.DECLARED ? current : null;
    }

    /** The element type of an array or a supported wrapper ({@code Optional}, {@code List}…), else {@code null}. */
    private static TypeMirror unwrapOnce(TypeMirror type) {
        if (type.getKind() == TypeKind.ARRAY) {
            return ((javax.lang.model.type.ArrayType) type).getComponentType();
        }
        if (type instanceof DeclaredType declared && declared.getTypeArguments().size() == 1
                && WRAPPERS.contains(((TypeElement) declared.asElement()).getQualifiedName().toString())) {
            return declared.getTypeArguments().getFirst();
        }
        return null;
    }

    /** The §5.2 conversion of {@code type} as a {@code Function<String, T>} expression, or {@code null}. */
    private String factoryCall(TypeElement type) {
        String name = type.getQualifiedName().toString();
        if (type.getKind() == ElementKind.ENUM) {
            return "ofEnum";
        }
        for (String[] candidate : new String[][] {{"of", STRING}, {"valueOf", STRING},
                {"parse", "java.lang.CharSequence"}}) {
            var method = staticFactory(type, candidate[0], candidate[1]);
            if (method != null) {
                return call(name + "." + candidate[0] + "(value)", method, name);
            }
        }
        if (type.getModifiers().contains(Modifier.ABSTRACT)) {
            return null;
        }
        for (ExecutableElement constructor : ElementFilter.constructorsIn(type.getEnclosedElements())) {
            if (constructor.getModifiers().contains(Modifier.PUBLIC) && constructor.getParameters().size() == 1
                    && erasure(constructor.getParameters().getFirst().asType()).equals(STRING)) {
                return call("new " + name + "(value)", constructor, name);
            }
        }
        return null;
    }

    /**
     * The lambda calling {@code expression}; a checked exception it declares becomes an
     * {@link IllegalArgumentException}, as the reflective converter wraps it (an unchecked one passes through).
     */
    private String call(String expression, ExecutableElement executable, String target) {
        var checked = executable.getThrownTypes().stream().filter(t -> !unchecked(t)).map(this::erasure).toList();
        if (checked.isEmpty()) {
            return "value -> " + expression;
        }
        return "value -> {\n                try {\n                    return " + expression + ";\n                } catch ("
                + String.join(" | ", checked) + " e) {\n                    // Neither the value nor the cause, which may quote it\n"
                + "                    throw new IllegalArgumentException(\"Cannot convert the value to "
                + target + ": \" + e.getClass().getName());\n                }\n            }";
    }

    private ExecutableElement staticFactory(TypeElement type, String name, String parameter) {
        var types = processingEnv.getTypeUtils();
        for (ExecutableElement method : ElementFilter.methodsIn(processingEnv.getElementUtils().getAllMembers(type))) {
            if (method.getSimpleName().contentEquals(name)
                    && method.getModifiers().containsAll(Set.of(Modifier.PUBLIC, Modifier.STATIC))
                    && method.getParameters().size() == 1
                    && erasure(method.getParameters().getFirst().asType()).equals(parameter)
                    && types.isAssignable(types.erasure(method.getReturnType()), types.erasure(type.asType()))) {
                return method;
            }
        }
        return null;
    }

    private boolean unchecked(TypeMirror thrown) {
        var elements = processingEnv.getElementUtils();
        var types = processingEnv.getTypeUtils();
        return types.isAssignable(thrown, elements.getTypeElement("java.lang.RuntimeException").asType())
                || types.isAssignable(thrown, elements.getTypeElement("java.lang.Error").asType());
    }

    /** Whether code of the application can name {@code type}: public, and public all the way out. */
    private static boolean accessible(TypeElement type) {
        Element current = type;
        while (current instanceof TypeElement) {
            if (!current.getModifiers().contains(Modifier.PUBLIC)) {
                return false;
            }
            current = current.getEnclosingElement();
        }
        return true;
    }

    private void writeConverters() {
        keepPreviousConverters();
        if (converterTypes.isEmpty() || converterPackage == null) {
            return;
        }
        var cases = new StringBuilder();
        converterTypes.forEach((name, type) -> {
            String call = factoryCall(type);
            String binary = processingEnv.getElementUtils().getBinaryName(type).toString();
            cases.append("            case \"").append(binary).append("\" -> ")
                    .append("ofEnum".equals(call)
                            ? "io.vidocq.microprofile.ravel.spi.ImplicitConversion.ofEnum(" + name + DOT_CLASS
                            : "io.vidocq.microprofile.ravel.spi.ImplicitConversion.of(" + name + ".class, " + call + ")")
                    .append(";\n");
        });
        String prefix = converterPackage.isEmpty() ? "" : converterPackage + ".";
        String simple = mainHolds(prefix + CONVERTERS_CLASS) ? CONVERTERS_CLASS + "Tests" : CONVERTERS_CLASS;
        String qualified = prefix + simple;
        String code = (converterPackage.isEmpty() ? "" : "package " + converterPackage + ";\n\n")
                + "/** Generated by Ravel's processor: the implicit converters of the application's types, without reflection. */\n"
                + GENERATED_MARKER
                + "public final class " + simple + " implements io.vidocq.microprofile.ravel.spi.GeneratedConverters {\n\n"
                + "    @Override\n    @SuppressWarnings(\"unchecked\")\n"
                + "    public <T> org.eclipse.microprofile.config.spi.Converter<T> converter(Class<T> type) {\n"
                + "        Object converter = switch (type.getName()) {\n"
                + cases
                + "            default -> null;\n        };\n"
                + "        return (org.eclipse.microprofile.config.spi.Converter<T>) converter;\n    }\n}\n";
        write(qualified, code, null);
        converterServices = qualified;
    }

    private String converterServices;

    /**
     * Adds the types the previous build's converters class handled that still exist and still take a generated
     * converter, and writes the class in that class's package: an IDE compiles the changed sources only, and the class
     * would lose the types of the others (BUG-20261222-57). Maven deletes the generated sources before a compilation.
     */
    private void keepPreviousConverters() {
        var elements = processingEnv.getElementUtils();
        for (String previous : previousLines(CONVERTERS_SERVICE)) {
            int dot = previous.lastIndexOf('.');
            String pkg = dot < 0 ? "" : previous.substring(0, dot);
            Matcher cases = CONVERTED.matcher(previousSource(pkg, previous.substring(dot + 1)));
            while (cases.find()) {
                TypeElement type = elements.getTypeElement(cases.group(1).replace('$', '.'));
                if (type != null && factoryCall(type) != null && accessible(type)) {
                    converterTypes.putIfAbsent(type.getQualifiedName().toString(), type);
                    converterPackage = pkg;
                }
            }
        }
    }

    private String previousSource(String pkg, String simpleName) {
        try {
            return processingEnv.getFiler().getResource(StandardLocation.SOURCE_OUTPUT, pkg, simpleName + ".java")
                    .getCharContent(true).toString();
        } catch (IOException | IllegalArgumentException _) {
            return "";
        }
    }

    /** The lines of {@code file} in the class output before this compilation, comments and blanks left out. */
    private List<String> previousLines(String file) {
        try {
            return processingEnv.getFiler().getResource(StandardLocation.CLASS_OUTPUT, "", file).getCharContent(true)
                    .toString().lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        } catch (IOException | IllegalArgumentException _) {
            return List.of(); // a first build
        }
    }

    /** A factory of an earlier build stays while it exists and its class was not compiled again. */
    private boolean stillGenerated(String factory) {
        var elements = processingEnv.getElementUtils();
        if (!factory.endsWith(FACTORY_SUFFIX) || elements.getTypeElement(factory) == null) {
            return false;
        }
        TypeElement type = elements.getTypeElement(factory.substring(0, factory.length() - FACTORY_SUFFIX.length()));
        return type == null || !compiled.contains(elements.getBinaryName(type).toString());
    }

    /**
     * Whether this compilation compiles tests for a main compilation whose output holds {@code qualifiedName}
     * (BUG-20261222-31): Maven and Eclipse compile a module's tests apart, the main classes on their path, and a test
     * {@code _RavelConverters} hid the main one when the tests ran, or Eclipse refused it as already defined. The
     * class lies outside this compilation's own output; when the compiler gives no file for it (Eclipse, for a class
     * read from a folder), the main output of the build tools' layout holds it.
     */
    private boolean mainHolds(String qualifiedName) {
        var elements = processingEnv.getElementUtils();
        TypeElement existing = elements.getTypeElement(qualifiedName);
        Path own = existing == null ? null : ownOutput();
        if (own == null) {
            return false;
        }
        JavaFileObject origin;
        try {
            origin = elements.getFileObjectOf(existing);
        } catch (RuntimeException _) {
            origin = null;
        }
        if (origin == null) {
            Path main = layoutMain(own);
            return main != null && Files.isRegularFile(main.resolve(qualifiedName.replace('.', '/') + ".class"));
        }
        try {
            return origin.getKind() == JavaFileObject.Kind.CLASS && !canonical(Path.of(origin.toUri())).startsWith(own);
        } catch (IllegalArgumentException | FileSystemNotFoundException _) {
            return false; // a class in a jar: a library's
        }
    }

    /** {@code classes} next to Maven's {@code test-classes}, {@code main} next to Gradle's {@code classes/java/test}. */
    private static Path layoutMain(Path testOutput) {
        Path parent = testOutput.getParent();
        if (parent != null && testOutput.endsWith("test-classes")) {
            return parent.resolve("classes");
        }
        return parent != null && testOutput.endsWith(Path.of("classes", "java", "test")) ? parent.resolve("main") : null;
    }

    private Path ownOutput() {
        try {
            var probe = processingEnv.getFiler().getResource(StandardLocation.CLASS_OUTPUT, "", "ravel-round-probe");
            return canonical(Path.of(probe.toUri()).getParent());
        } catch (IOException | IllegalArgumentException | FileSystemNotFoundException _) {
            return null;
        }
    }

    private static Path canonical(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException _) {
            return path.toAbsolutePath().normalize();
        }
    }

    private void writeServices() {
        previousLines(FACTORIES_SERVICE).stream().filter(this::stillGenerated).forEach(factories::add);
        writeService(FACTORIES_SERVICE, factories);
        if (converterServices != null) {
            writeService(CONVERTERS_SERVICE, Set.of(converterServices));
        }
    }

    private void writeService(String path, Set<String> providers) {
        if (providers.isEmpty() && previousLines(path).isEmpty()) {
            return;
        }
        try {
            var resource = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", path);
            try (Writer writer = resource.openWriter()) {
                for (String provider : providers) {
                    writer.write(provider);
                    writer.write('\n');
                }
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                    "Ravel: cannot write " + path + " (" + e.getMessage() + "); the reflective path is used");
        }
    }

    // ---- helpers ----

    private void write(String qualifiedName, String code, Element origin) {
        try {
            var file = origin == null
                    ? processingEnv.getFiler().createSourceFile(qualifiedName)
                    : processingEnv.getFiler().createSourceFile(qualifiedName, origin);
            try (Writer writer = file.openWriter()) {
                writer.write(code);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                    "Ravel: cannot write " + qualifiedName + " (" + e.getMessage() + "); the reflective path is used");
        }
    }

    private void note(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, message, element);
    }

    private String packageOf(TypeElement type) {
        return processingEnv.getElementUtils().getPackageOf(type).getQualifiedName().toString();
    }

    private String erasure(TypeMirror type) {
        TypeMirror erased = processingEnv.getTypeUtils().erasure(type);
        return erased.toString().replaceAll("<.*>", "");
    }

    private String boxed(TypeMirror type) {
        if (type.getKind().isPrimitive()) {
            return processingEnv.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type)
                    .getQualifiedName().toString();
        }
        return erasure(type);
    }

    /** The type a value is cast to before being set: the boxed type of a primitive, else the field's type. */
    private String castType(TypeMirror type) {
        return type.getKind().isPrimitive() ? boxed(type) : type.toString();
    }

    private boolean containsTypeVariable(TypeMirror type) {
        if (type.getKind() == TypeKind.TYPEVAR) {
            return true;
        }
        if (type instanceof DeclaredType declared) {
            return declared.getTypeArguments().stream().anyMatch(this::containsTypeVariable);
        }
        if (type.getKind() == TypeKind.ARRAY) {
            return containsTypeVariable(((javax.lang.model.type.ArrayType) type).getComponentType());
        }
        return type.getKind() == TypeKind.WILDCARD;
    }

    private static javax.lang.model.element.AnnotationMirror annotation(Element element, String name) {
        for (var mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(name)) {
                return mirror;
            }
        }
        return null;
    }

    private static String stringMember(javax.lang.model.element.AnnotationMirror annotation, String member) {
        for (var entry : annotation.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(member)) {
                return String.valueOf(entry.getValue().getValue());
            }
        }
        return null;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}

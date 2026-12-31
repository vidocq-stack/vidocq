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
package io.vidocq.jakartaee.champollion.codegen.apt;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Filer;
import javax.annotation.processing.Messager;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbPropertyOrder;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.annotation.JsonbTypeSerializer;

import javax.lang.model.element.PackageElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code @JsonbStatic} annotation processor: generates, for each annotated record,
 * a source file {@code <FQN>$$Binding.java} that implements
 * {@code io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding<TargetType>} and accumulates
 * the binding list in
 * {@code META-INF/services/io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding}.
 *
 * <p>M5.2: limited to records whose components are primitive types or
 * {@link String}. Containers (List/Map/Optional/Array) will be added in M5.3.</p>
 */
@SupportedAnnotationTypes({JsonbStaticProcessor.JSONB_STATIC, RestBindings.PATH})
@SupportedSourceVersion(SourceVersion.RELEASE_25)
public final class JsonbStaticProcessor extends AbstractProcessor {

    private static final String SERVICE_FILE =
            "META-INF/services/io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding";

    /** Suffix of a generated binding's name, after the record's. */
    private static final String BINDING_SUFFIX = "$$Binding";

    /** What precedes the name of a record, in a diagnostic. */
    private static final String STATIC_RECORD = "@JsonbStatic record ";

    /** What precedes the name of the annotation an element carries, in a diagnostic. */
    private static final String CARRIES = " carries @";

    /** The end of the diagnostic of an annotation only the runtime applies. */
    private static final String RUNTIME_ONLY = ", which only the runtime applies;"
            + " remove @JsonbStatic to keep the runtime mapping";
    // Qualified names the component types are matched against.
    private static final String JAVA_LANG_STRING = "java.lang.String";
    private static final String JAVA_LANG_INTEGER = "java.lang.Integer";
    private static final String JAVA_LANG_LONG = "java.lang.Long";
    private static final String JAVA_LANG_SHORT = "java.lang.Short";
    private static final String JAVA_LANG_BYTE = "java.lang.Byte";
    private static final String JAVA_LANG_FLOAT = "java.lang.Float";
    private static final String JAVA_LANG_DOUBLE = "java.lang.Double";
    private static final String JAVA_LANG_BOOLEAN = "java.lang.Boolean";
    private static final String JAVA_UTIL_LIST = "java.util.List";
    private static final String JAVA_UTIL_OPTIONAL = "java.util.Optional";
    private static final String JAVA_UTIL_MAP = "java.util.Map";

    // Fragments of the generated source shared by the emit* helpers; the
    // numeric suffix is the indentation, in spaces.
    private static final String INDENT_8 = "        ";
    private static final String INDENT_12 = "            ";
    private static final String INDENT_20 = "                    ";
    private static final String CLOSE_4 = "    }";
    private static final String CLOSE_8 = "        }";
    private static final String CLOSE_12 = "            }";
    private static final String CLOSE_20 = "                    }";
    private static final String IF_8 = "        if (";
    private static final String IF_VALUE_NOT_NULL_20 = "                    if (__ev != JsonParser.Event.VALUE_NULL) ";
    private static final String IF_VALUE_NULL_20 = "                    if (__ev == JsonParser.Event.VALUE_NULL) ";
    private static final String DECLARE_AEV_20 = "                    JsonParser.Event __aev;";
    private static final String WRITE_END_12 = "            g.writeEnd();";
    private static final String NOT_NULL_THEN = " != null) {";
    private static final String G_WRITE = "g.write(";
    private static final String SPACE_G_WRITE = " g.write(";
    private static final String WRITE_ELEMENT = ") g.write(__e);";
    private static final String ASSIGN_ZERO = " = 0;";
    private static final String ASSIGN_NULL = " = null;";
    private static final String ASSIGN_ARR = " = __arr;";
    /** The parser on the current value, refused with a {@code JsonbException} unless a number (BUG-20261210-110). */
    private static final String NUMBER_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.numberAt(";
    /**
     * The current number as an {@code int}, {@code long}, {@code short} or {@code byte}, refused with a
     * {@code JsonbException} unless a number that type holds exactly; {@code getInt()} kept the low-order bits
     * (BUG-20261223-70). Followed by the parser and the event.
     */
    private static final String INT_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.intAt(";
    private static final String LONG_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.longAt(";
    private static final String SHORT_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.shortAt(";
    private static final String BYTE_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.byteAt(";
    private static final String P_EV = "p, __ev)";
    /** The arguments of a call on the current array element, closing the call and the statement around it. */
    private static final String P_AEV_CLOSE = "p, __aev));";
    /** The current value as a boolean, refused with a {@code JsonbException} unless one (BUG-20261210-110). */
    private static final String BOOLEAN_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.booleanAt(";
    private static final String NUMBER_AT_EV = NUMBER_AT + P_EV;
    private static final String NUMBER_AT_AEV = NUMBER_AT + "p, __aev)";
    /** The current value as text, refused with a {@code JsonbException} unless a string or a number (BUG-20261210-110). */
    private static final String STRING_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.stringAt(";
    /** The enum constant the current value names, refused with a {@code JsonbException} otherwise (BUG-20261210-110). */
    private static final String ENUM_AT = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf.enumAt(";
    /** The call of the generated helper that writes a float as the runtime does, before its argument. */
    private static final String FLOAT_NUMBER = "__float(";
    /** What a generated reader refuses a JSON null for a primitive with, before the property's name. */
    private static final String NULL_FOR_PRIMITIVE = "null for the primitive property ";
    /** The exception a generated reader refuses a value of the wrong shape with. */
    private static final String THROW_JSONB = "throw new jakarta.json.bind.JsonbException(";

    /** Processor option: {@code false} turns off the bindings of the types JAX-RS resources reach. */
    static final String REST_OPTION = "champollion.jsonb.rest";
    /**
     * Processor option: comma-separated names of types to bind with the types they reach, whatever annotations the
     * compilation holds. Vidocq's {@code generate} goal passes the types of a dependency that the application's
     * resources reach, listed in its {@value #DEPENDENCY_TYPES_FILE}.
     */
    static final String TYPES_OPTION = "champollion.jsonb.types";
    /** The types of other compilations the resources reach, by binary name: a dependency's, to bind there. */
    static final String DEPENDENCY_TYPES_FILE = "META-INF/champollion/dependency-types";
    /**
     * The application types the code gives a JAX-RS {@code Response} as its entity, by binary name: those without a
     * binding are bound by reflection, and Vidocq's module check opens their packages from this list.
     */
    static final String RESPONSE_ENTITIES_FILE = "META-INF/champollion/rest-entity-types";
    private static final String JSONB_BINDING = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding";
    static final String JSONB_STATIC = "io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic";
    /** The bindings generated for the types resources reach, and their type: kept across incremental builds. */
    private static final String REST_BINDINGS_FILE = "META-INF/champollion/rest-bindings";

    private final Set<String> generatedBindings = new LinkedHashSet<>();
    /** Binding name to the canonical name of its type, for the bindings of the types resources reach. */
    private final java.util.Map<String, String> restBindings = new java.util.LinkedHashMap<>();
    /** The types of this compilation, every round's: a binding can only be generated in their packages. */
    private final Set<TypeElement> compiled = new java.util.HashSet<>();
    /** The binary names of the types of other compilations the resources reach. */
    private final Set<String> dependencyTypes = new java.util.TreeSet<>();
    private final Set<String> responseEntityTypes = new java.util.TreeSet<>();
    private boolean responseEntitiesNoted;
    private boolean namedTypesDone;

    @Override
    public Set<String> getSupportedOptions() {
        return Set.of(REST_OPTION, TYPES_OPTION);
    }

    /** With {@value #TYPES_OPTION}, every compilation: the types to bind need carry no annotation. */
    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return namedTypes().isEmpty() ? super.getSupportedAnnotationTypes() : Set.of("*");
    }

    private List<String> namedTypes() {
        String option = processingEnv == null ? null : processingEnv.getOptions().get(TYPES_OPTION);
        if (option == null || option.isBlank()) return List.of();
        return java.util.Arrays.stream(option.split(",")).map(String::trim).filter(n -> !n.isEmpty()).toList();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment env) {
        for (Element root : env.getRootElements()) addCompiled(root);
        if (!namedTypesDone && !namedTypes().isEmpty()) {
            namedTypesDone = true;
            bindNamedTypes();
        }
        for (TypeElement annotation : annotations) {
            String name = annotation.getQualifiedName().toString();
            if (RestBindings.PATH.equals(name) && !"false".equals(processingEnv.getOptions().get(REST_OPTION))) {
                generateRestBindings(env.getElementsAnnotatedWith(annotation));
            } else if (JSONB_STATIC.equals(name)) {
                // With "*" supported (TYPES_OPTION), the other annotations of the compilation come here too.
                env.getElementsAnnotatedWith(annotation).forEach(this::processStatic);
            }
        }
        if (env.processingOver() && !generatedBindings.isEmpty()) {
            writeServicesFile();
        }
        if (env.processingOver() && !dependencyTypes.isEmpty()) writeList(DEPENDENCY_TYPES_FILE, dependencyTypes);
        if (env.processingOver() && !responseEntityTypes.isEmpty()) writeList(RESPONSE_ENTITIES_FILE, responseEntityTypes);
        // Never claims: other processors (Cassini's, Vauban's) read @Path too.
        return false;
    }

    /** Binds the types {@value #TYPES_OPTION} names, and the types they reach. */
    private void bindNamedTypes() {
        List<TypeElement> types = new java.util.ArrayList<>();
        for (String name : namedTypes()) {
            TypeElement type = processingEnv.getElementUtils().getTypeElement(name.replace('$', '.'));
            if (type != null) {
                types.add(type);
                // Run over a dependency's classes, the processor sees the named ones only: the types of their
                // packages, which the bindings may hold, belong to the same jar (a package lives in one module).
                processingEnv.getElementUtils().getPackageOf(type).getEnclosedElements().forEach(this::addCompiled);
            }
        }
        generate(new RestBindings(processingEnv, compiled).collectTypes(types));
    }

    /** A type annotated {@code @JsonbStatic}: a record gets its binding. */
    private void processStatic(Element annotated) {
        if (annotated.getKind() != ElementKind.RECORD) {
            error(annotated, "@JsonbStatic only supported on records (M5.2). Got: " + annotated.getKind());
            return;
        }
        processRecord((TypeElement) annotated);
    }

    private void addCompiled(Element element) {
        if (element instanceof TypeElement type) {
            compiled.add(type);
            for (Element member : type.getEnclosedElements()) addCompiled(member);
        }
    }

    /**
     * Generates a binding for each type the resources of {@code resources} reach that the generated code can map,
     * and says, as a note, which ones keep the runtime mapping and why.
     */
    private void generateRestBindings(Set<? extends Element> resources) {
        if (resources.isEmpty()) return;
        // The generated code implements io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding: a named module that does not
        // read io.vidocq.jakartaee.champollion.jsonb would not compile it. Leave such a module to the runtime mapping.
        var module = processingEnv.getElementUtils().getModuleOf(resources.iterator().next());
        if (module != null && !module.isUnnamed()
                && processingEnv.getElementUtils().getTypeElement(module, JSONB_BINDING) == null) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                    "Champollion: module " + module.getQualifiedName() + " does not read io.vidocq.jakartaee.champollion.jsonb;"
                            + " the types its resources exchange keep the reflective JSON-B mapping at run time");
            return;
        }
        RestBindings found = new RestBindings(processingEnv, compiled).collect(resources);
        for (TypeElement entity : found.responseEntities()) {
            responseEntityTypes.add(processingEnv.getElementUtils().getBinaryName(entity).toString());
        }
        if (!found.responseEntitiesRead() && !responseEntitiesNoted) {
            responseEntitiesNoted = true;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, "Champollion: this compiler does not"
                    + " expose its trees; the entities given a JAX-RS Response keep the reflective JSON-B mapping");
        }
        generate(found);
    }

    /** Writes the bindings of the types {@code found} models, and notes why the others keep the runtime mapping. */
    private void generate(RestBindings found) {
        java.util.Map<RestBindings.Model, String> names = new java.util.LinkedHashMap<>();
        for (RestBindings.Model model : found.models()) {
            if (!restBindings.containsKey(model.bindingName())) names.put(model, model.bindingName());
        }
        // Every model may refer to any other one, and to the bindings of @JsonbStatic records.
        java.util.Map<TypeElement, String> all = found.bindingNames();
        for (var entry : names.entrySet()) {
            RestBindings.Model model = entry.getKey();
            try (Writer w = processingEnv.getFiler().createSourceFile(entry.getValue(), model.type()).openWriter()) {
                w.write(new RestBindingEmitter(model, all).source());
            } catch (IOException ex) {
                error(model.type(), "Failed to generate the JSON-B binding: " + ex.getMessage());
                continue;
            }
            generatedBindings.add(entry.getValue());
            restBindings.put(entry.getValue(), model.typeName());
        }
        for (var skipped : found.skipped().entrySet()) {
            if (RestBindings.NOT_COMPILED.equals(skipped.getValue())) {
                dependencyTypes.add(processingEnv.getElementUtils().getBinaryName(skipped.getKey()).toString());
            }
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                    "Champollion: " + skipped.getKey().getQualifiedName()
                            + " keeps the reflective JSON-B mapping at run time: " + skipped.getValue(),
                    skipped.getKey());
        }
    }

    private void processRecord(TypeElement recordType) {
        String simpleName = recordType.getSimpleName().toString();
        // Nested types: we must reconstruct the binary name with '$' but the source
        // file has a name derived from the simple name. For M5.2, only top-level types are accepted.
        if (!(recordType.getEnclosingElement() instanceof PackageElement pkg)) {
            error(recordType, "@JsonbStatic only supported on top-level records in M5.2");
            return;
        }
        String recordRefusal = recordRefusal(recordType);
        if (recordRefusal != null) {
            error(recordType, recordRefusal);
            return;
        }
        String pkgName = pkg.getQualifiedName().toString();
        String bindingSimple = simpleName + BINDING_SUFFIX;
        String bindingFqn = pkgName.isEmpty() ? bindingSimple : pkgName + "." + bindingSimple;
        String targetFqn = recordType.getQualifiedName().toString();

        List<? extends RecordComponentElement> comps = recordType.getRecordComponents();

        // Validation: components supported in M5.2.
        String refusal = jsonNameClash(comps);
        for (int i = 0; refusal == null && i < comps.size(); i++) refusal = componentRefusal(targetFqn, comps.get(i));
        if (refusal != null) {
            error(recordType, refusal);
            return;
        }

        // Single emission mode: Java source compiled by javac (workspace APT-first
        // rule, codegen audit CG-03). The former Class-File fast path for
        // primitives+String records was removed — readable, debuggable output wins
        // over saving one javac round trip.
        try (Writer w = processingEnv.getFiler().createSourceFile(bindingFqn, recordType).openWriter();
             PrintWriter pw = new PrintWriter(w)) {
            emit(pw, pkgName, bindingSimple, targetFqn, comps, writeOrder(recordType, comps));
        } catch (IOException ex) {
            error(recordType, "Failed to generate binding: " + ex.getMessage());
            return;
        }
        generatedBindings.add(bindingFqn);
    }

    /**
     * Why the binding cannot map {@code recordType} as a whole, or {@code null}: a codec it declares or inherits,
     * which the runtime writes it by, or a {@code @JsonbTypeInfo} it carries or inherits, whose discriminator the
     * runtime writes and the binding does not (BUG-20261215-11).
     */
    private static String recordRefusal(TypeElement recordType) {
        String name = STATIC_RECORD + recordType.getQualifiedName();
        String declared = declaredCodec(recordType);
        if (declared != null) return name + CARRIES + declared + RUNTIME_ONLY;
        String typeInfo = declaredCodec(recordType, TYPE_INFO);
        if (typeInfo != null) return name + CARRIES + typeInfo + RUNTIME_ONLY;
        String inherited = inheritedWriteCodec(recordType);
        if (inherited == null) inherited = inheritedCodec(recordType, TYPE_INFO);
        if (inherited == null) return null;
        return name + " implements " + inherited
                + ", which only the runtime applies to it; remove @JsonbStatic to keep the runtime mapping";
    }

    /**
     * The components the binding writes, in the runtime's order: those {@code @JsonbPropertyOrder} on the record
     * names, in its order, then the others in their declaration order; transient ones left out (BUG-20261215-11).
     * A name is matched against the JSON names first, then against the Java names (BUG-20261216-04).
     */
    private List<RecordComponentElement> writeOrder(TypeElement recordType,
                                                    List<? extends RecordComponentElement> comps) {
        List<RecordComponentElement> written = new java.util.ArrayList<>();
        for (var c : comps) {
            if (!isJsonbTransient(c)) written.add(c);
        }
        JsonbPropertyOrder order = recordType.getAnnotation(JsonbPropertyOrder.class);
        if (order == null) return written;
        List<RecordComponentElement> ordered = new java.util.ArrayList<>();
        for (String name : order.value()) {
            var named = written.stream().filter(c -> jsonbName(c).equals(name)).findFirst()
                    .or(() -> written.stream().filter(c -> c.getSimpleName().contentEquals(name)).findFirst());
            named.ifPresent(c -> {
                written.remove(c);
                ordered.add(c);
            });
        }
        ordered.addAll(written);
        return ordered;
    }

    /**
     * M5.5: supported components = primitives, String, List&lt;X&gt;, Optional&lt;X&gt;,
     * primitive arrays, String[], Map&lt;String,X&gt;, and records annotated
     * {@code @JsonbStatic} (referenced via {@code new <X>$$Binding()}).
     */
    private static boolean isSupportedComponentType(TypeMirror tm) {
        return switch (tm.getKind()) {
            case INT, LONG, DOUBLE, FLOAT, SHORT, BYTE, BOOLEAN -> true;
            case DECLARED -> {
                DeclaredType dt = (DeclaredType) tm;
                String fqn = dt.asElement().toString();
                if (JAVA_LANG_STRING.equals(fqn)) yield true;
                if (isEnum(dt)) yield true;
                if (isStaticRecord(dt)) yield true;
                if (JAVA_UTIL_LIST.equals(fqn) || JAVA_UTIL_OPTIONAL.equals(fqn)) {
                    var args = dt.getTypeArguments();
                    if (args.size() != 1) yield false;
                    TypeMirror inner = args.get(0);
                    yield isLeafType(inner) || isInnerComplex(inner);
                }
                if (JAVA_UTIL_MAP.equals(fqn)) {
                    var args = dt.getTypeArguments();
                    if (args.size() != 2) yield false;
                    TypeMirror keyT = args.get(0);
                    if (keyT.getKind() != javax.lang.model.type.TypeKind.DECLARED
                            || !JAVA_LANG_STRING.equals(((DeclaredType) keyT).asElement().toString())) {
                        yield false;
                    }
                    TypeMirror valT = args.get(1);
                    yield isLeafType(valT) || isInnerComplex(valT);
                }
                yield false;
            }
            case ARRAY -> {
                TypeMirror comp = ((ArrayType) tm).getComponentType();
                yield switch (comp.getKind()) {
                    case INT, LONG, DOUBLE, BOOLEAN -> true;
                    case DECLARED -> JAVA_LANG_STRING.equals(comp.toString());
                    default -> false;
                };
            }
            default -> false;
        };
    }

    /** "Leaf" types allowed inside containers: boxed primitives, String. */
    private static boolean isLeafType(TypeMirror tm) {
        if (tm.getKind() == javax.lang.model.type.TypeKind.DECLARED) {
            String fqn = ((DeclaredType) tm).asElement().toString();
            return switch (fqn) {
                case JAVA_LANG_STRING, JAVA_LANG_INTEGER, JAVA_LANG_LONG,
                     JAVA_LANG_DOUBLE, JAVA_LANG_FLOAT, JAVA_LANG_SHORT,
                     JAVA_LANG_BYTE, JAVA_LANG_BOOLEAN -> true;
                default -> false;
            };
        }
        return false;
    }

    /** True if the declared type references a record annotated {@code @JsonbStatic}. */
    private static boolean isStaticRecord(DeclaredType dt) {
        var elem = dt.asElement();
        return elem.getKind() == javax.lang.model.element.ElementKind.RECORD
                && elem.getAnnotation(JsonbStatic.class) != null;
    }

    /**
     * The enum or the {@code @JsonbStatic} record {@code tm} is or holds (as the argument of a container) that declares
     * an adapter, a serializer or a deserializer, or implements an interface declaring an adapter or a serializer,
     * described, or {@code null}: the binding would write and read the enum's constants' names (BUG-20261210-28), or
     * call the binding of the record, compiled apart, that writes its components (BUG-20261210-109).
     */
    private static String enumWithDeclaredCodec(TypeMirror tm) {
        if (tm.getKind() != javax.lang.model.type.TypeKind.DECLARED) return null;
        DeclaredType dt = (DeclaredType) tm;
        TypeElement element = (TypeElement) dt.asElement();
        if (isEnum(dt) || isStaticRecord(dt)) {
            String kind = isEnum(dt) ? "enum " : "record ";
            String declared = declaredCodec(element);
            if (declared != null) return kind + element.getQualifiedName() + CARRIES + declared;
            String inherited = inheritedWriteCodec(element);
            if (inherited != null) return kind + element.getQualifiedName() + " implements " + inherited;
        }
        for (TypeMirror argument : dt.getTypeArguments()) {
            String inArgument = enumWithDeclaredCodec(argument);
            if (inArgument != null) return inArgument;
        }
        return null;
    }

    /** True if the declared type is an enum (any enum — no annotation needed). */
    private static boolean isEnum(DeclaredType dt) {
        return dt.asElement().getKind() == javax.lang.model.element.ElementKind.ENUM;
    }

    /**
     * True if {@code tm} is an acceptable complex type as an internal container
     * parameter or Map value: enum or {@code @JsonbStatic} record.
     */
    private static boolean isInnerComplex(TypeMirror tm) {
        if (tm.getKind() != javax.lang.model.type.TypeKind.DECLARED) return false;
        DeclaredType dt = (DeclaredType) tm;
        return isEnum(dt) || isStaticRecord(dt);
    }

    /** Binary name of the generated binding for a static record: {@code <FQN>$$Binding}. */
    private static String bindingFqnOf(DeclaredType dt) {
        return ((TypeElement) dt.asElement()).getQualifiedName().toString() + BINDING_SUFFIX;
    }

    // ============================================================
    // JSON-B customization annotations (component, its accessor or its field,
    // RestBindings.componentMembers) — ported from the former BindingBytecodeEmitter (CG-03).
    // ============================================================

    /** JSON name of a component: the first non-empty @JsonbProperty value of its members, otherwise simpleName. */
    private static String jsonbName(RecordComponentElement c) {
        for (var member : RestBindings.componentMembers(c)) {
            var prop = member.getAnnotation(JsonbProperty.class);
            if (prop != null && !prop.value().isEmpty()) return prop.value();
        }
        return c.getSimpleName().toString();
    }

    /**
     * The simple name of the {@code @JsonbTypeAdapter}, {@code @JsonbTypeSerializer} or {@code @JsonbTypeDeserializer}
     * {@code type} declares, or {@code null}: a binding would map a record by its components and an enum by its
     * constants' names, past what the type declares (BUG-20261210-26).
     */
    private static String declaredCodec(TypeElement type) {
        return declaredCodec(type, DECLARED_CODECS);
    }

    /**
     * The first interface of {@code type}, breadth first at any depth, that declares a {@code @JsonbTypeAdapter} or a
     * {@code @JsonbTypeSerializer}, described ({@code interface demo.Credential carries @JsonbTypeSerializer}), or
     * {@code null}. The runtime writes the record by that codec wherever it appears; its binding, which the binding of
     * another record calls directly, would write its components (BUG-20261210-109). A deserializer does not count: the
     * runtime reads a type by its own only.
     */
    private static String inheritedWriteCodec(TypeElement type) {
        return inheritedCodec(type, WRITE_CODECS);
    }

    /** The first interface of {@code type}, breadth first at any depth, carrying one of {@code codecs}, described. */
    private static String inheritedCodec(TypeElement type, java.util.Set<String> codecs) {
        java.util.Deque<TypeElement> todo = new java.util.ArrayDeque<>();
        for (TypeMirror i : type.getInterfaces()) todo.add((TypeElement) ((DeclaredType) i).asElement());
        java.util.Set<TypeElement> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            TypeElement itf = todo.poll();
            if (seen.add(itf)) {
                String declared = declaredCodec(itf, codecs);
                if (declared != null) return "interface " + itf.getQualifiedName() + CARRIES + declared;
                for (TypeMirror i : itf.getInterfaces()) todo.add((TypeElement) ((DeclaredType) i).asElement());
            }
        }
        return null;
    }

    /** The simple name of the first of {@code codecs} {@code type} carries, or {@code null}. */
    private static String declaredCodec(TypeElement type, java.util.Set<String> codecs) {
        for (var annotation : type.getAnnotationMirrors()) {
            String name = ((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName().toString();
            if (codecs.contains(name)) return name.substring(name.lastIndexOf('.') + 1);
        }
        return null;
    }

    /** The annotations by which a type declares how it is written (JSON-B 3.0 §4.7.1, §4.7.2). */
    private static final java.util.Set<String> WRITE_CODECS = java.util.Set.of(
            JsonbTypeAdapter.class.getName(), JsonbTypeSerializer.class.getName());

    /** The annotations by which a class declares how it is written or read (JSON-B 3.0 §4.7.1, §4.7.2). */
    private static final java.util.Set<String> DECLARED_CODECS = java.util.Set.of(
            JsonbTypeAdapter.class.getName(), JsonbTypeSerializer.class.getName(),
            JsonbTypeDeserializer.class.getName());

    /** The annotation by which a type, or a supertype, has the runtime write a discriminator (JSON-B 3.0 §4.8). */
    private static final java.util.Set<String> TYPE_INFO = java.util.Set.of(JsonbTypeInfo.class.getName());

    /**
     * True if the component, its accessor or its field carry {@code @JsonbTransient}, or the accessor implements an
     * interface method that does: the runtime hides that component too.
     */
    private boolean isJsonbTransient(RecordComponentElement c) {
        for (var member : RestBindings.componentMembers(c)) {
            if (member.getAnnotation(JsonbTransient.class) != null) return true;
        }
        return interfaceMethodWith(c, JsonbTransient.class) != null;
    }

    /**
     * The interface method, named as {@code demo.Priced.price()}, that the accessor of component {@code c} implements
     * and that carries {@code annotation}, or {@code null}.
     */
    private String interfaceMethodWith(RecordComponentElement c,
                                       Class<? extends java.lang.annotation.Annotation> annotation) {
        var accessor = c.getAccessor();
        if (accessor == null) return null;
        TypeElement recordType = (TypeElement) c.getEnclosingElement();
        java.util.Deque<TypeMirror> todo = new java.util.ArrayDeque<>(recordType.getInterfaces());
        while (!todo.isEmpty()) {
            TypeElement itf = (TypeElement) ((DeclaredType) todo.poll()).asElement();
            todo.addAll(itf.getInterfaces());
            for (var m : javax.lang.model.util.ElementFilter.methodsIn(itf.getEnclosedElements())) {
                if (m.getAnnotation(annotation) != null
                        && processingEnv.getElementUtils().overrides(accessor, m, recordType)) {
                    return itf.getQualifiedName() + "." + m.getSimpleName() + "()";
                }
            }
        }
        return null;
    }

    /**
     * JSON-B 3.0 §3.7: two properties cannot share a JSON name; the read switch could not tell them apart. The
     * diagnostic of the first two that do, or {@code null}.
     */
    private String jsonNameClash(List<? extends RecordComponentElement> comps) {
        java.util.Map<String, String> componentByJsonName = new java.util.HashMap<>();
        for (var c : comps) {
            if (isJsonbTransient(c)) continue;
            String previous = componentByJsonName.putIfAbsent(jsonbName(c), c.getSimpleName().toString());
            if (previous != null) {
                return "@JsonbStatic components " + previous + " and " + c.getSimpleName()
                        + " have the same JSON name \"" + jsonbName(c) + "\"";
            }
        }
        return null;
    }

    /**
     * Why the binding of record {@code recordName} cannot map component {@code c}: a type it does not support, an
     * enum that declares a codec, or an annotation only the runtime applies ({@link #componentCodec}); {@code null}
     * when it can.
     */
    private String componentRefusal(String recordName, RecordComponentElement c) {
        if (!isSupportedComponentType(c.asType())) {
            return "@JsonbStatic component type not supported in M5.2: " + c.asType()
                    + " (only primitives + String supported — containers in M5.3)";
        }
        String codecEnum = enumWithDeclaredCodec(c.asType());
        if (codecEnum != null) {
            return "@JsonbStatic component " + c.getSimpleName() + ": " + codecEnum + RUNTIME_ONLY;
        }
        if (isJsonbTransient(c)) return null;
        String componentCodec = componentCodec(c);
        String component = STATIC_RECORD + recordName + " component " + c.getSimpleName();
        if (componentCodec != null) return component + CARRIES + componentCodec + RUNTIME_ONLY;
        String formatSource = outerNumberFormat(c);
        if (formatSource != null) {
            return component + " takes @" + JsonbNumberFormat.class.getSimpleName() + " from " + formatSource
                    + RUNTIME_ONLY;
        }
        return null;
    }

    /**
     * Where the runtime finds, past the component, its accessor and its field, the {@code @JsonbNumberFormat} it
     * formats number component {@code c} with: the interface method the accessor implements, the record, its
     * package; {@code null} when none or {@code c} is no number (BUG-20261215-11).
     */
    private String outerNumberFormat(RecordComponentElement c) {
        if (!isNumber(c.asType())) return null;
        String method = interfaceMethodWith(c, JsonbNumberFormat.class);
        if (method != null) return "the interface method " + method;
        TypeElement recordType = (TypeElement) c.getEnclosingElement();
        if (recordType.getAnnotation(JsonbNumberFormat.class) != null) return "the record";
        PackageElement pkg = processingEnv.getElementUtils().getPackageOf(recordType);
        return pkg.getAnnotation(JsonbNumberFormat.class) != null ? "the package " + pkg.getQualifiedName() : null;
    }

    /**
     * The simple name of the annotation by which the runtime writes or reads component {@code c} otherwise than by
     * its type, which the binding does not apply, or {@code null}: {@code @JsonbTypeAdapter},
     * {@code @JsonbTypeSerializer}, {@code @JsonbTypeDeserializer}, and {@code @JsonbNumberFormat} on a number. The
     * binding would write the raw value, a masked one in clear (BUG-20261212-37). A {@code @JsonbDateFormat} does not
     * count: no type a binding maps is a date.
     */
    private String componentCodec(RecordComponentElement c) {
        var members = RestBindings.componentMembers(c);
        for (var annotation : List.of(JsonbTypeAdapter.class, JsonbTypeSerializer.class, JsonbTypeDeserializer.class)) {
            for (var member : members) {
                if (member.getAnnotation(annotation) != null) return annotation.getSimpleName();
            }
        }
        if (isNumber(c.asType())) {
            for (var member : members) {
                if (member.getAnnotation(JsonbNumberFormat.class) != null) return JsonbNumberFormat.class.getSimpleName();
            }
        }
        return null;
    }

    /** Whether the runtime formats a value of type {@code t} by {@code @JsonbNumberFormat}: a number, boxed or not. */
    private boolean isNumber(TypeMirror t) {
        return switch (t.getKind()) {
            case INT, LONG, DOUBLE, FLOAT, SHORT, BYTE -> true;
            case DECLARED -> processingEnv.getTypeUtils().isAssignable(t,
                    processingEnv.getElementUtils().getTypeElement("java.lang.Number").asType());
            default -> false;
        };
    }

    /**
     * Whether a null component {@code c} is written as JSON null, as the runtime decides: {@code @JsonbNillable}
     * (its value) or {@code @JsonbProperty(nillable = true)} on the accessor, else on the field, else
     * {@code @JsonbNillable} on the record, else on its package (BUG-20261215-11).
     */
    private boolean isJsonbNillable(RecordComponentElement c) {
        var members = RestBindings.componentMembers(c);
        // The component itself comes last and holds nothing the accessor or the field do not.
        List<Element> lookup = List.copyOf(members.subList(0, members.size() - 1));
        return new RestBindings(processingEnv, compiled).nillable((TypeElement) c.getEnclosingElement(), lookup);
    }

    /**
     * Pre-quotes a member name for {@code RawJsonKeyWriter.writeKeyRawWithColon}
     * (RFC 8259 section 7 escaping done once at build time).
     * Example: {@code name} becomes {@code "name":}.
     */
    private static String preQuoteJson(String name) {
        var sb = new StringBuilder(name.length() + 3).append('"');
        appendEscaped(sb, name);
        return sb.append('"').append(':').toString();
    }

    /** Java string literal (escaped) for emission into generated source. */
    private static String lit(String value) {
        var sb = new StringBuilder(value.length() + 2).append('"');
        appendEscaped(sb, value);
        return sb.append('"').toString();
    }

    /** Shared escaping — valid for both RFC 8259 keys and Java string literals. */
    private static void appendEscaped(StringBuilder sb, String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
    }

    private void emit(PrintWriter pw, String pkg, String bindingName,
                      String targetFqn, List<? extends RecordComponentElement> comps,
                      List<RecordComponentElement> written) {
        if (!pkg.isEmpty()) {
            pw.println("package " + pkg + ";");
            pw.println();
        }
        pw.println("import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding;");
        pw.println("import jakarta.json.stream.JsonGenerator;");
        pw.println("import jakarta.json.stream.JsonParser;");
        pw.println();
        pw.println("/** Generated by champollion-codegen-apt — do not edit. */");
        pw.println("public final class " + bindingName + " implements JsonbBinding<" + targetFqn + "> {");
        pw.println();
        pw.println("    @Override public Class<" + targetFqn + "> type() { return " + targetFqn + ".class; }");
        pw.println();

        // ===== write =====
        pw.println("    @Override");
        pw.println("    public void write(JsonGenerator g, " + targetFqn + " value) {");
        pw.println("        if (value == null) { g.writeNull(); return; }");
        pw.println("        g.writeStartObject();");
        // @JsonbTransient components are left out, the others come in @JsonbPropertyOrder's order (writeOrder).
        for (var c : written) emitWriteComponent(pw, c, jsonbName(c), isJsonbNillable(c));
        pw.println("        g.writeEnd();");
        pw.println(CLOSE_4);
        pw.println();

        // ===== read =====
        pw.println("    @Override");
        pw.println("    public " + targetFqn + " read(JsonParser p) {");
        pw.println("        JsonParser.Event e = p.next();");
        pw.println("        if (e == JsonParser.Event.VALUE_NULL) return null;");
        pw.println("        if (e != JsonParser.Event.START_OBJECT) {");
        pw.println(INDENT_12 + THROW_JSONB + "\"Expected START_OBJECT, got \" + e);");
        pw.println(CLOSE_8);
        for (var c : comps) {
            emitReadDeclaration(pw, c);
        }
        pw.println("        while ((e = p.next()) != JsonParser.Event.END_OBJECT) {");
        pw.println("            if (e != JsonParser.Event.KEY_NAME) {");
        pw.println("                " + THROW_JSONB + "\"Expected KEY_NAME, got \" + e);");
        pw.println(CLOSE_12);
        pw.println("            String __key = p.getString();");
        pw.println("            JsonParser.Event __ev = p.next();");
        pw.println("            switch (__key) {");
        for (var c : comps) {
            if (isJsonbTransient(c)) continue;   // @JsonbTransient: no read mapping
            String name = c.getSimpleName().toString();
            pw.println("                case " + lit(jsonbName(c)) + " -> {");
            emitReadComponent(pw, c, "_" + name);
            pw.println("                }");
        }
        pw.println("                default -> {");
        pw.println("                    if (__ev == JsonParser.Event.START_OBJECT) p.skipObject();");
        pw.println("                    else if (__ev == JsonParser.Event.START_ARRAY) p.skipArray();");
        pw.println("                }");
        pw.println(CLOSE_12);
        pw.println(CLOSE_8);
        pw.print("        return new " + targetFqn + "(");
        for (int i = 0; i < comps.size(); i++) {
            if (i > 0) pw.print(", ");
            pw.print("_" + comps.get(i).getSimpleName());
        }
        pw.println(");");
        pw.println(CLOSE_4);
        pw.println();
        // Raw-key fast path (P4): pre-quoted RFC 8259 keys when the generator is
        // champollion's (same optimization the former bytecode emitter applied).
        pw.println("    private static void __writeKey(JsonGenerator g, String preQuotedWithColon, String name) {");
        pw.println("        if (g instanceof io.vidocq.jakartaee.champollion.spi.RawJsonKeyWriter __rw) __rw.writeKeyRawWithColon(preQuotedWithColon);");
        pw.println("        else g.writeKey(name);");
        pw.println(CLOSE_4);
        pw.println();
        // A float as the runtime writes it (RuntimeBindingRegistry.floatNumber, BUG-20261216-04).
        pw.println("    private static java.math.BigDecimal " + FLOAT_NUMBER + "float f) {");
        pw.println("        if (Float.isNaN(f) || Float.isInfinite(f)) {");
        pw.println("            throw new NumberFormatException(\"JSON does not allow NaN or Infinity\");");
        pw.println(CLOSE_8);
        pw.println("        return new java.math.BigDecimal(Float.toString(f));");
        pw.println(CLOSE_4);
        pw.println("}");
    }

    // ============================================================
    // Code generation helpers (write side)
    // ============================================================

    private void emitWriteComponent(PrintWriter pw, RecordComponentElement c,
                                    String jsonName, boolean nillable) {
        String name = c.getSimpleName().toString();
        String accessor = "value." + name + "()";
        // Key emission goes through the generated __writeKey helper: raw pre-quoted
        // fast path when the generator implements RawJsonKeyWriter, jakarta fallback
        // otherwise (parity with the former bytecode emitter, P4 optimization).
        String key = "__writeKey(g, " + lit(preQuoteJson(jsonName) ) + ", " + lit(jsonName) + ");";
        TypeMirror tm = c.asType();
        switch (tm.getKind()) {
            case INT, SHORT, BYTE -> pw.println(INDENT_8 + key + " g.write((int) " + accessor + ");");
            case LONG -> pw.println(INDENT_8 + key + SPACE_G_WRITE + accessor + ");");
            case DOUBLE -> pw.println(INDENT_8 + key + SPACE_G_WRITE + accessor + ");");
            case FLOAT -> pw.println(INDENT_8 + key + SPACE_G_WRITE + floatNumber(accessor) + ");");
            case BOOLEAN -> pw.println(INDENT_8 + key + SPACE_G_WRITE + accessor + ");");
            case DECLARED -> emitWriteDeclared(pw, (DeclaredType) tm, accessor, key, nillable);
            case ARRAY -> emitWriteArray(pw, (ArrayType) tm, accessor, key, nillable);
            default -> {
                // Unreachable: isSupportedComponentType rejects any other component kind.
            }
        }
    }

    private void emitWriteDeclared(PrintWriter pw, DeclaredType dt, String accessor, String key, boolean nillable) {
        String fqn = dt.asElement().toString();
        if (JAVA_LANG_STRING.equals(fqn)) {
            pw.println(IF_8 + accessor + " != null) { " + key + SPACE_G_WRITE + accessor + "); }");
        } else if (isEnum(dt)) {
            pw.println(IF_8 + accessor + " != null) { " + key + SPACE_G_WRITE + accessor + ".name()); }");
        } else if (isStaticRecord(dt)) {
            // Nested @JsonbStatic record: direct delegation to the generated binding of the subtype.
            String binding = bindingFqnOf(dt);
            pw.println(IF_8 + accessor + NOT_NULL_THEN);
            pw.println(INDENT_12 + key);
            pw.println("            new " + binding + "().write(g, " + accessor + ");");
            pw.println(CLOSE_8);
        } else if (JAVA_UTIL_LIST.equals(fqn)) {
            TypeMirror elem = dt.getTypeArguments().get(0);
            pw.println(IF_8 + accessor + NOT_NULL_THEN);
            pw.println(INDENT_12 + key);
            pw.println("            g.writeStartArray();");
            String elemFqn = ((TypeElement) ((DeclaredType) elem).asElement()).getQualifiedName().toString();
            pw.println("            for (" + elemFqn + " __e : " + accessor + ") {");
            pw.println("                if (__e == null) g.writeNull(); else " + writeInline("__e", elem) + ";");
            pw.println(CLOSE_12);
            pw.println(WRITE_END_12);
            pw.println(CLOSE_8);
        } else if (JAVA_UTIL_OPTIONAL.equals(fqn)) {
            TypeMirror inner = dt.getTypeArguments().get(0);
            pw.println(IF_8 + accessor + " != null && " + accessor + ".isPresent()) {");
            String innerFqn = ((TypeElement) ((DeclaredType) inner).asElement()).getQualifiedName().toString();
            pw.println(INDENT_12 + innerFqn + " __v = " + accessor + ".get();");
            pw.println(INDENT_12 + key);
            pw.println(INDENT_12 + writeInline("__v", inner) + ";");
            pw.println(CLOSE_8);
        } else if (JAVA_UTIL_MAP.equals(fqn)) {
            TypeMirror valT = dt.getTypeArguments().get(1);
            String valFqn = ((TypeElement) ((DeclaredType) valT).asElement()).getQualifiedName().toString();
            pw.println(IF_8 + accessor + NOT_NULL_THEN);
            pw.println(INDENT_12 + key);
            pw.println("            g.writeStartObject();");
            pw.println("            for (java.util.Map.Entry<String, " + valFqn + "> __en : " + accessor + ".entrySet()) {");
            pw.println("                g.writeKey(__en.getKey());");
            pw.println("                if (__en.getValue() == null) g.writeNull(); else " + writeInline("__en.getValue()", valT) + ";");
            pw.println(CLOSE_12);
            pw.println(WRITE_END_12);
            pw.println(CLOSE_8);
        }
        // §3.14.1 / §4.3 @JsonbNillable: a null value of any type is written as JSON null. Every branch above ends
        // with the not-null test this else completes; an Optional, null or empty, is absent as the runtime sees it, so
        // a nillable one is written null too (BUG-20261215-11).
        if (nillable) emitWriteNullElse(pw, key);
    }

    private static void emitWriteNullElse(PrintWriter pw, String key) {
        pw.println("        else { " + key + " g.writeNull(); }");
    }

    private static void emitWriteArray(PrintWriter pw, ArrayType arrayType, String accessor, String key,
                                       boolean nillable) {
        TypeMirror comp = arrayType.getComponentType();
        pw.println(IF_8 + accessor + NOT_NULL_THEN);
        pw.println(INDENT_12 + key);
        pw.println("            g.writeStartArray();");
        switch (comp.getKind()) {
            case INT -> pw.println("            for (int __e : " + accessor + WRITE_ELEMENT);
            case LONG -> pw.println("            for (long __e : " + accessor + WRITE_ELEMENT);
            case DOUBLE -> pw.println("            for (double __e : " + accessor + WRITE_ELEMENT);
            case BOOLEAN -> pw.println("            for (boolean __e : " + accessor + WRITE_ELEMENT);
            case DECLARED -> {
                // String[]
                pw.println("            for (String __e : " + accessor + ") {");
                pw.println("                if (__e == null) g.writeNull(); else g.write(__e);");
                pw.println(CLOSE_12);
            }
            default -> {
                // Unreachable: isSupportedComponentType rejects any other array component.
            }
        }
        pw.println(WRITE_END_12);
        pw.println(CLOSE_8);
        if (nillable) emitWriteNullElse(pw, key);
    }

    /**
     * Returns a Java expression (without the final {@code ;}) that emits
     * {@code expr} into the current {@code g} generator. Covers String, boxed
     * leaves, enums, and {@code @JsonbStatic} records.
     */
    private static String writeInline(String expr, TypeMirror tm) {
        if (tm.getKind() != javax.lang.model.type.TypeKind.DECLARED) {
            return G_WRITE + expr + ")";
        }
        DeclaredType dt = (DeclaredType) tm;
        if (isStaticRecord(dt)) {
            return "new " + bindingFqnOf(dt) + "().write(g, " + expr + ")";
        }
        if (isEnum(dt)) {
            return G_WRITE + expr + ".name())";
        }
        String fqn = dt.asElement().toString();
        return switch (fqn) {
            case JAVA_LANG_STRING -> G_WRITE + expr + ")";
            case JAVA_LANG_INTEGER, JAVA_LANG_SHORT, JAVA_LANG_BYTE -> G_WRITE + expr + ".intValue())";
            case JAVA_LANG_LONG -> G_WRITE + expr + ".longValue())";
            case JAVA_LANG_DOUBLE -> G_WRITE + expr + ".doubleValue())";
            case JAVA_LANG_FLOAT -> G_WRITE + floatNumber(expr + ".floatValue()") + ")";
            case JAVA_LANG_BOOLEAN -> G_WRITE + expr + ".booleanValue())";
            default -> "g.write(String.valueOf(" + expr + "))";
        };
    }

    /**
     * The number the runtime writes for the {@code float} {@code expr}: the decimal value {@code Float.toString}
     * gives, written as a {@code BigDecimal}, through the binding's {@code __float}; a {@code NaN} or an infinity
     * refused as the generator refuses a {@code double} one. Widened to {@code double}, {@code 0.1f} was written
     * {@code 0.10000000149011612} (BUG-20261216-04).
     */
    private static String floatNumber(String expr) {
        return FLOAT_NUMBER + expr + ")";
    }

    // ============================================================
    // Code generation helpers (read side)
    // ============================================================

    private void emitReadDeclaration(PrintWriter pw, RecordComponentElement c) {
        String name = c.getSimpleName().toString();
        TypeMirror tm = c.asType();
        switch (tm.getKind()) {
            case INT -> pw.println("        int _" + name + ASSIGN_ZERO);
            case SHORT -> pw.println("        short _" + name + ASSIGN_ZERO);
            case BYTE -> pw.println("        byte _" + name + ASSIGN_ZERO);
            case LONG -> pw.println("        long _" + name + " = 0L;");
            case DOUBLE -> pw.println("        double _" + name + " = 0.0;");
            case FLOAT -> pw.println("        float _" + name + " = 0.0f;");
            case BOOLEAN -> pw.println("        boolean _" + name + " = false;");
            case DECLARED -> {
                DeclaredType dt = (DeclaredType) tm;
                String fqn = dt.asElement().toString();
                if (JAVA_UTIL_LIST.equals(fqn)) {
                    String elemFqn = ((TypeElement) ((DeclaredType) dt.getTypeArguments().get(0)).asElement())
                            .getQualifiedName().toString();
                    pw.println("        java.util.List<" + elemFqn + "> _" + name + ASSIGN_NULL);
                } else if (JAVA_UTIL_OPTIONAL.equals(fqn)) {
                    String inner = ((TypeElement) ((DeclaredType) dt.getTypeArguments().get(0)).asElement())
                            .getQualifiedName().toString();
                    pw.println("        java.util.Optional<" + inner + "> _" + name + " = java.util.Optional.empty();");
                } else if (JAVA_UTIL_MAP.equals(fqn)) {
                    String valFqn = ((TypeElement) ((DeclaredType) dt.getTypeArguments().get(1)).asElement())
                            .getQualifiedName().toString();
                    pw.println("        java.util.Map<String, " + valFqn + "> _" + name + ASSIGN_NULL);
                } else if (isEnum(dt) || isStaticRecord(dt)) {
                    String f = ((TypeElement) dt.asElement()).getQualifiedName().toString();
                    pw.println(INDENT_8 + f + " _" + name + ASSIGN_NULL);
                } else {
                    pw.println("        String _" + name + ASSIGN_NULL);
                }
            }
            case ARRAY -> {
                TypeMirror comp = ((ArrayType) tm).getComponentType();
                String typeStr = switch (comp.getKind()) {
                    case INT -> "int[]";
                    case LONG -> "long[]";
                    case DOUBLE -> "double[]";
                    case BOOLEAN -> "boolean[]";
                    case DECLARED -> "String[]";
                    default -> "Object[]";
                };
                pw.println(INDENT_8 + typeStr + " _" + name + ASSIGN_NULL);
            }
            default -> {
                // Unreachable: isSupportedComponentType rejects any other component kind.
            }
        }
    }

    private void emitReadComponent(PrintWriter pw, RecordComponentElement c, String target) {
        TypeMirror tm = c.asType();
        if (tm.getKind().isPrimitive()) {
            // A JSON null cannot go into a primitive: refused as the runtime refuses it (BUG-20261216-04).
            pw.println(IF_VALUE_NULL_20 + THROW_JSONB + lit(NULL_FOR_PRIMITIVE + jsonbName(c)) + ");");
        }
        switch (tm.getKind()) {
            case INT -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + INT_AT + P_EV + ";");
            case SHORT -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + SHORT_AT + P_EV + ";");
            case BYTE -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + BYTE_AT + P_EV + ";");
            case LONG -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + LONG_AT + P_EV + ";");
            case DOUBLE -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + NUMBER_AT_EV + ".getBigDecimal().doubleValue();");
            case FLOAT -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + NUMBER_AT_EV + ".getBigDecimal().floatValue();");
            case BOOLEAN -> pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + BOOLEAN_AT + "__ev);");
            case DECLARED -> {
                DeclaredType dt = (DeclaredType) tm;
                String fqn = dt.asElement().toString();
                if (JAVA_LANG_STRING.equals(fqn)) {
                    pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + STRING_AT + "p, __ev);");
                } else if (isEnum(dt)) {
                    String f = ((TypeElement) dt.asElement()).getQualifiedName().toString();
                    pw.println(IF_VALUE_NOT_NULL_20 + target + " = " + ENUM_AT + f + ".class, p, __ev);");
                } else if (isStaticRecord(dt)) {
                    // Delegation to <X>$$Binding. The binding may be bytecode (read
                    // returns Object) or parameterized source (read returns T). Cast
                    // explicitly to cover both.
                    String binding = bindingFqnOf(dt);
                    String f = ((TypeElement) dt.asElement()).getQualifiedName().toString();
                    pw.println(IF_VALUE_NULL_20 + target + ASSIGN_NULL);
                    pw.println("                    else {");
                    pw.println("                        JsonParser __primed = new io.vidocq.jakartaee.champollion.jsonb.spi.PrimedJsonParser(__ev, p);");
                    pw.println("                        " + target + " = (" + f + ") new " + binding + "().read(__primed);");
                    pw.println(CLOSE_20);
                } else if (JAVA_UTIL_LIST.equals(fqn)) {
                    TypeMirror elem = dt.getTypeArguments().get(0);
                    String elemFqn = ((TypeElement) ((DeclaredType) elem).asElement()).getQualifiedName().toString();
                    emitReadNullOr(pw, target);
                    pw.println("                    if (__ev != JsonParser.Event.START_ARRAY) " + THROW_JSONB + "\"Expected START_ARRAY, got \" + __ev);");
                    pw.println("                    java.util.ArrayList<" + elemFqn + "> __list = new java.util.ArrayList<>();");
                    pw.println(DECLARE_AEV_20);
                    pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) {");
                    pw.println("                        if (__aev == JsonParser.Event.VALUE_NULL) __list.add(null);");
                    pw.println("                        else __list.add(" + readInline("__aev", "p", elem) + ");");
                    pw.println(CLOSE_20);
                    pw.println(INDENT_20 + target + " = __list;");
                    pw.println(CLOSE_20);
                } else if (JAVA_UTIL_OPTIONAL.equals(fqn)) {
                    TypeMirror inner = dt.getTypeArguments().get(0);
                    pw.println(IF_VALUE_NULL_20 + target + " = java.util.Optional.empty();");
                    pw.println("                    else " + target + " = java.util.Optional.of(" + readInline("__ev", "p", inner) + ");");
                } else if (JAVA_UTIL_MAP.equals(fqn)) {
                    TypeMirror valT = dt.getTypeArguments().get(1);
                    String valFqn = ((TypeElement) ((DeclaredType) valT).asElement()).getQualifiedName().toString();
                    emitReadNullOr(pw, target);
                    pw.println("                    if (__ev != JsonParser.Event.START_OBJECT) " + THROW_JSONB + "\"Expected START_OBJECT, got \" + __ev);");
                    pw.println("                    java.util.LinkedHashMap<String, " + valFqn + "> __map = new java.util.LinkedHashMap<>();");
                    pw.println("                    JsonParser.Event __mev;");
                    pw.println("                    while ((__mev = p.next()) != JsonParser.Event.END_OBJECT) {");
                    pw.println("                        if (__mev != JsonParser.Event.KEY_NAME) " + THROW_JSONB + "\"Expected KEY_NAME, got \" + __mev);");
                    pw.println("                        String __k = p.getString();");
                    pw.println("                        JsonParser.Event __vev = p.next();");
                    pw.println("                        if (__vev == JsonParser.Event.VALUE_NULL) __map.put(__k, null);");
                    pw.println("                        else __map.put(__k, " + readInline("__vev", "p", valT) + ");");
                    pw.println(CLOSE_20);
                    pw.println(INDENT_20 + target + " = __map;");
                    pw.println(CLOSE_20);
                }
            }
            case ARRAY -> {
                TypeMirror comp = ((ArrayType) tm).getComponentType();
                emitReadNullOr(pw, target);
                pw.println("                    if (__ev != JsonParser.Event.START_ARRAY) " + THROW_JSONB + "\"Expected START_ARRAY, got \" + __ev);");
                switch (comp.getKind()) {
                    case INT -> {
                        pw.println("                    java.util.ArrayList<Integer> __ints = new java.util.ArrayList<>();");
                        pw.println(DECLARE_AEV_20);
                        pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) __ints.add(" + INT_AT + P_AEV_CLOSE);
                        pw.println("                    int[] __arr = new int[__ints.size()];");
                        pw.println("                    for (int __i = 0; __i < __arr.length; __i++) __arr[__i] = __ints.get(__i);");
                        pw.println(INDENT_20 + target + ASSIGN_ARR);
                    }
                    case LONG -> {
                        pw.println("                    java.util.ArrayList<Long> __longs = new java.util.ArrayList<>();");
                        pw.println(DECLARE_AEV_20);
                        pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) __longs.add(" + LONG_AT + P_AEV_CLOSE);
                        pw.println("                    long[] __arr = new long[__longs.size()];");
                        pw.println("                    for (int __i = 0; __i < __arr.length; __i++) __arr[__i] = __longs.get(__i);");
                        pw.println(INDENT_20 + target + ASSIGN_ARR);
                    }
                    case DOUBLE -> {
                        pw.println("                    java.util.ArrayList<Double> __doubles = new java.util.ArrayList<>();");
                        pw.println(DECLARE_AEV_20);
                        pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) __doubles.add(" + NUMBER_AT_AEV + ".getBigDecimal().doubleValue());");
                        pw.println("                    double[] __arr = new double[__doubles.size()];");
                        pw.println("                    for (int __i = 0; __i < __arr.length; __i++) __arr[__i] = __doubles.get(__i);");
                        pw.println(INDENT_20 + target + ASSIGN_ARR);
                    }
                    case BOOLEAN -> {
                        pw.println("                    java.util.ArrayList<Boolean> __bools = new java.util.ArrayList<>();");
                        pw.println(DECLARE_AEV_20);
                        pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) __bools.add(" + BOOLEAN_AT + "__aev));");
                        pw.println("                    boolean[] __arr = new boolean[__bools.size()];");
                        pw.println("                    for (int __i = 0; __i < __arr.length; __i++) __arr[__i] = __bools.get(__i);");
                        pw.println(INDENT_20 + target + ASSIGN_ARR);
                    }
                    case DECLARED -> {
                        // String[]
                        pw.println("                    java.util.ArrayList<String> __ss = new java.util.ArrayList<>();");
                        pw.println(DECLARE_AEV_20);
                        pw.println("                    while ((__aev = p.next()) != JsonParser.Event.END_ARRAY) {");
                        pw.println("                        __ss.add(__aev == JsonParser.Event.VALUE_NULL ? null : " + STRING_AT + P_AEV_CLOSE);
                        pw.println(CLOSE_20);
                        pw.println(INDENT_20 + target + " = __ss.toArray(new String[0]);");
                    }
                    default -> {
                        // Unreachable: isSupportedComponentType rejects any other array component.
                    }
                }
                pw.println(CLOSE_20);
            }
            default -> {
                // Unreachable: isSupportedComponentType rejects any other component kind.
            }
        }
    }

    /**
     * Opens the read of a container component: a JSON {@code null} sets it to {@code null} (§3.14.1), anything else
     * goes to the block the caller emits next and closes with {@code CLOSE_20}.
     */
    private static void emitReadNullOr(PrintWriter pw, String target) {
        pw.println(IF_VALUE_NULL_20 + target + ASSIGN_NULL);
        pw.println("                    else {");
    }

    /** Reads the current value as a leaf type. {@code ev} = event already consumed for this value. */
    private static String readLeaf(String ev, String p, String fqn) {
        return switch (fqn) {
            case JAVA_LANG_INTEGER -> INT_AT + p + ", " + ev + ")";
            case JAVA_LANG_LONG -> LONG_AT + p + ", " + ev + ")";
            case JAVA_LANG_DOUBLE -> NUMBER_AT + p + ", " + ev + ").getBigDecimal().doubleValue()";
            case JAVA_LANG_FLOAT -> NUMBER_AT + p + ", " + ev + ").getBigDecimal().floatValue()";
            case JAVA_LANG_SHORT -> SHORT_AT + p + ", " + ev + ")";
            case JAVA_LANG_BYTE -> BYTE_AT + p + ", " + ev + ")";
            case JAVA_LANG_BOOLEAN -> BOOLEAN_AT + ev + ")";
            default -> STRING_AT + p + ", " + ev + ")";
        };
    }

    /**
     * Returns a Java expression that reads a value from parser {@code p},
     * assuming the leading event {@code ev} has already been consumed. For
     * static records, returns an expression that creates the binding and invokes
     * it via a {@code PrimedJsonParser}.
     */
    private static String readInline(String ev, String p, TypeMirror tm) {
        if (tm.getKind() != javax.lang.model.type.TypeKind.DECLARED) {
            return readLeaf(ev, p, "?");
        }
        DeclaredType dt = (DeclaredType) tm;
        if (isStaticRecord(dt)) {
            String b = bindingFqnOf(dt);
            String targetFqn = ((TypeElement) dt.asElement()).getQualifiedName().toString();
            // Explicit cast: the binding may be raw bytecode (Object read) or
            // parameterized source (T read). The cast covers both cases.
            return "(" + targetFqn + ") new " + b + "().read(new io.vidocq.jakartaee.champollion.jsonb.spi.PrimedJsonParser(" + ev + ", " + p + "))";
        }
        if (isEnum(dt)) {
            String f = ((TypeElement) dt.asElement()).getQualifiedName().toString();
            return ENUM_AT + f + ".class, " + p + ", " + ev + ")";
        }
        return readLeaf(ev, p, dt.asElement().toString());
    }

    /** Services already written by a previous round or an incremental build, to append to. */
    private static Set<String> readExistingServices(Filer filer) {
        // Sorted, as the rest bindings below: written in the order of the compilations, the file changed at an
        // incremental build that changed nothing, and vidocq:dev restarted the application layer (BUG-20261121-02).
        Set<String> all = new java.util.TreeSet<>();
        try {
            FileObject existing = filer.getResource(StandardLocation.CLASS_OUTPUT, "", SERVICE_FILE);
            try (var reader = new BufferedReader(
                    new InputStreamReader(existing.openInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.strip();
                    if (!line.isEmpty() && !line.startsWith("#")) all.add(line);
                }
            }
        } catch (IOException _) {
            // No services file yet on the first round: nothing to append to.
        }
        return all;
    }

    /**
     * Whether the type a binding was generated for still exists and still gets one: annotated {@code @JsonbStatic},
     * or reached by a resource in an earlier build ({@code previousRest}, binding name to type name).
     */
    private boolean stillStatic(String bindingFqn, java.util.Map<String, String> previousRest) {
        if (generatedBindings.contains(bindingFqn)) return true;
        String restType = previousRest.get(bindingFqn);
        if (restType != null) return processingEnv.getElementUtils().getTypeElement(restType) != null;
        if (!bindingFqn.endsWith(BINDING_SUFFIX)) return true;
        TypeElement target = processingEnv.getElementUtils()
                .getTypeElement(bindingFqn.substring(0, bindingFqn.length() - BINDING_SUFFIX.length()));
        return target != null && target.getAnnotation(JsonbStatic.class) != null;
    }

    /** The bindings an earlier build generated for the types resources reached: binding name to type name. */
    private java.util.Map<String, String> readPreviousRestBindings() {
        java.util.Map<String, String> previous = new java.util.LinkedHashMap<>();
        try {
            FileObject existing = processingEnv.getFiler()
                    .getResource(StandardLocation.CLASS_OUTPUT, "", REST_BINDINGS_FILE);
            try (var reader = new BufferedReader(
                    new InputStreamReader(existing.openInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq > 0) previous.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
                }
            }
        } catch (IOException _) {
            // First build: nothing generated before.
        }
        return previous;
    }

    private void writeServicesFile() {
        Filer filer = processingEnv.getFiler();
        try {
            // Read existing services (to append across multi-rounds / incremental builds)
            Set<String> all = readExistingServices(filer);
            java.util.Map<String, String> previousRest = readPreviousRestBindings();
            // An incremental build keeps the entries it did not regenerate, but not one whose record is gone or no
            // longer @JsonbStatic: its binding class would be stale, or missing at run time.
            all.removeIf(binding -> !stillStatic(binding, previousRest));
            all.addAll(generatedBindings);
            java.util.Map<String, String> rest = new java.util.TreeMap<>();
            for (var e : previousRest.entrySet()) {
                if (all.contains(e.getKey())) rest.put(e.getKey(), e.getValue());
            }
            rest.putAll(restBindings);
            if (!rest.isEmpty()) {
                FileObject marker = filer.createResource(StandardLocation.CLASS_OUTPUT, "", REST_BINDINGS_FILE);
                try (var w = marker.openWriter()) {
                    for (var e : rest.entrySet()) w.write(e.getKey() + "=" + e.getValue() + "\n");
                }
            }
            FileObject f = filer.createResource(StandardLocation.CLASS_OUTPUT, "", SERVICE_FILE);
            try (var w = f.openWriter()) {
                for (String s : all) {
                    w.write(s);
                    w.write('\n');
                }
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write " + SERVICE_FILE + ": " + e.getMessage());
        }
    }

    /**
     * Writes {@code types}, one binary name per line, to {@code file}: the types of other compilations the resources
     * reach, for Vidocq's {@code generate} goal to bind in the dependency that holds them ({@value #TYPES_OPTION}),
     * or the entities given a {@code Response}, for its module check.
     */
    private void writeList(String file, Set<String> types) {
        try {
            FileObject f = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", file);
            try (var w = f.openWriter()) {
                for (String type : types) w.write(type + "\n");
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Failed to write " + file + ": " + e.getMessage());
        }
    }

    private void error(Element where, String message) {
        Messager m = processingEnv.getMessager();
        m.printMessage(Diagnostic.Kind.ERROR, message, where);
    }
}

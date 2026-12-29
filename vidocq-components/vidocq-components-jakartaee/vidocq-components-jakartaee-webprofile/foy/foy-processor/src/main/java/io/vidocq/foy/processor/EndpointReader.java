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
package io.vidocq.foy.processor;

import io.vidocq.foy.processor.EndpointModel.Kind;
import io.vidocq.foy.processor.EndpointModel.Role;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads a {@code @ServerEndpoint} or a {@code @ClientEndpoint} class, and reports what the specification refuses as compile errors
 * (WEBSOCKET.md section 9.4, Jakarta WebSocket 2.2 chapter 4).
 */
final class EndpointReader {

    private static final String PKG = "jakarta.websocket.";
    private static final String SERVER_ENDPOINT = PKG + "server.ServerEndpoint";
    private static final String CLIENT_ENDPOINT = PKG + "ClientEndpoint";
    private static final Set<String> DEFAULT_CONFIGURATORS = Set.of(PKG + "server.ServerEndpointConfig.Configurator",
            PKG + "ClientEndpointConfig.Configurator");
    private static final String PATH_PARAM = PKG + "server.PathParam";
    private static final String SESSION = PKG + "Session";
    private static final String STRING = "java.lang.String";
    private static final String BYTE_BUFFER = "java.nio.ByteBuffer";
    private static final String BYTES = "byte[]";
    private static final String VALUE = "value";

    private static final Map<Kind, String> ANNOTATIONS = new EnumMap<>(Map.of(Kind.OPEN, "OnOpen",
            Kind.MESSAGE, "OnMessage", Kind.CLOSE, "OnClose", Kind.ERROR, "OnError"));

    /** What each kind of method takes besides the path parameters, by type; a message method: the session only. */
    private static final Map<Kind, Map<String, Role>> ROLES = new EnumMap<>(Map.of(
            Kind.OPEN, Map.of(SESSION, Role.SESSION, PKG + "EndpointConfig", Role.CONFIG),
            Kind.MESSAGE, Map.of(SESSION, Role.SESSION),
            Kind.CLOSE, Map.of(SESSION, Role.SESSION, PKG + "CloseReason", Role.CLOSE_REASON),
            Kind.ERROR, Map.of(SESSION, Role.SESSION, "java.lang.Throwable", Role.THROWABLE)));

    /** The same, as a refusal says it. */
    private static final Map<Kind, String> TAKEN = new EnumMap<>(Map.of(
            Kind.OPEN, "a Session, an EndpointConfig and @PathParam parameters",
            Kind.CLOSE, "a Session, a CloseReason and @PathParam parameters",
            Kind.ERROR, "a Session, a Throwable and @PathParam parameters"));

    /** The native types of a message; a decoded object may come from two. */
    private enum Native {
        TEXT, BINARY, PONG;

        @Override
        public String toString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** What the container makes of a message without a decoder; the primitives and their boxes come from a text. */
    private static final Map<String, Native> NATIVE_TYPES = Map.of(STRING, Native.TEXT,
            "java.io.Reader", Native.TEXT, BYTES, Native.BINARY, BYTE_BUFFER, Native.BINARY,
            "java.io.InputStream", Native.BINARY, PKG + "PongMessage", Native.PONG);
    /** What a method takes the parts of. */
    private static final Set<String> PARTIAL_TYPES = Set.of(STRING, BYTES, BYTE_BUFFER);

    private static final List<String> TEXT_FORMS = List.of("Text", "TextStream");
    private static final List<String> BINARY_FORMS = List.of("Binary", "BinaryStream");

    /** Ends the reading of an endpoint: what is wrong, and where. */
    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient Element at;

        Refused(Element at, String message) {
            super(message);
            this.at = at;
        }
    }

    private final TypeElement type;
    private final ProcessingEnvironment env;
    private final Elements elements;
    private final Types types;
    /** The types the encoders take. */
    private final List<TypeMirror> encoded = new ArrayList<>();
    /** The types the decoders give, from each native type. */
    private final Map<Native, List<TypeMirror>> decoded = new EnumMap<>(Native.class);
    /** The method that takes each native type. */
    private final Map<Native, String> takers = new EnumMap<>(Native.class);
    private final Map<Kind, String> single = new EnumMap<>(Kind.class);
    /** {@code null} for a client endpoint, which has none. */
    private EndpointPath path;

    private EndpointReader(TypeElement type, ProcessingEnvironment env) {
        this.type = type;
        this.env = env;
        this.elements = env.getElementUtils();
        this.types = env.getTypeUtils();
    }

    /** Whether {@code type} is annotated with {@code @ServerEndpoint} or {@code @ClientEndpoint}. */
    static boolean isAnnotated(TypeElement type) {
        return isServer(type) || AnnotationReader.find(type, CLIENT_ENDPOINT) != null;
    }

    /** A class that is both is read as a server endpoint: the container reads the class file for the other side. */
    private static boolean isServer(TypeElement type) {
        return AnnotationReader.find(type, SERVER_ENDPOINT) != null;
    }

    /**
     * Whether the container deploys {@code type}, annotated: the scan leaves out a class that is not public and
     * concrete (section 4.8), which a warning tells here.
     */
    static boolean isDeployable(TypeElement type, ProcessingEnvironment env) {
        boolean deployable = type.getKind() == ElementKind.CLASS && !type.getModifiers().contains(Modifier.ABSTRACT);
        for (Element e = type; deployable && e instanceof TypeElement; e = e.getEnclosingElement()) {
            deployable = e.getModifiers().contains(Modifier.PUBLIC);
        }
        if (!deployable) {
            env.getMessager().printMessage(Diagnostic.Kind.WARNING, "foy: " + type.getQualifiedName()
                    + (isServer(type) ? " is annotated with @ServerEndpoint but is not a public concrete class: it is not deployed"
                    : " is annotated with @ClientEndpoint but is not a public concrete class: Foy does not connect it"),
                    type);
        }
        return deployable;
    }

    /** The model of {@code type}, annotated; empty when it is refused: a compile error is then reported. */
    static Optional<EndpointModel> read(TypeElement type, ProcessingEnvironment env) {
        try {
            return Optional.of(new EndpointReader(type, env).read());
        } catch (Refused e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "foy: " + e.getMessage(), e.at);
            return Optional.empty();
        }
    }

    private EndpointModel read() throws Refused {
        boolean server = isServer(type);
        AnnotationMirror annotation = AnnotationReader.find(type, server ? SERVER_ENDPOINT : CLIENT_ENDPOINT);
        Map<String, AnnotationValue> values = AnnotationReader.values(annotation, env);
        String declared = server ? (String) values.get(VALUE).getValue() : null;
        path = server ? EndpointPath.parse(declared) : null;
        if (server && path.refusal() != null) {
            throw new Refused(type, type.getQualifiedName() + ": " + path.refusal());
        }
        List<TypeMirror> encoders = classes(values.get("encoders"));
        List<TypeMirror> decoders = classes(values.get("decoders"));
        for (TypeMirror encoder : encoders) {
            encoded.addAll(typeArguments(encoder, "Encoder", TEXT_FORMS));
            encoded.addAll(typeArguments(encoder, "Encoder", BINARY_FORMS));
        }
        decoded.put(Native.TEXT, new ArrayList<>());
        decoded.put(Native.BINARY, new ArrayList<>());
        for (TypeMirror decoder : decoders) {
            decoded.get(Native.TEXT).addAll(typeArguments(decoder, "Decoder", TEXT_FORMS));
            decoded.get(Native.BINARY).addAll(typeArguments(decoder, "Decoder", BINARY_FORMS));
        }
        String configurator = name((TypeMirror) values.get("configurator").getValue());
        return new EndpointModel(declared,
                AnnotationReader.strings(values.get("subprotocols")), names(encoders), names(decoders),
                DEFAULT_CONFIGURATORS.contains(configurator) ? null : configurator, methods());
    }

    // ---------------------------------------------------------------- encoders and decoders

    private static List<TypeMirror> classes(AnnotationValue value) {
        return AnnotationReader.list(value).stream().map(v -> (TypeMirror) v.getValue()).toList();
    }

    /**
     * The types {@code coder} gives the {@code forms} of {@code Encoder} or {@code Decoder} it implements.
     *
     * @throws Refused when it gives one no exact type: the container could not tell what the coder is for
     */
    private List<TypeMirror> typeArguments(TypeMirror coder, String api, List<String> forms) throws Refused {
        List<TypeMirror> found = new ArrayList<>();
        for (String form : forms) {
            String formName = PKG + api + "." + form;
            TypeElement target = elements.getTypeElement(formName);
            if (target == null || !types.isAssignable(types.erasure(coder), types.erasure(target.asType()))) {
                continue;
            }
            TypeMirror argument = typeArgument(coder, target);
            if (argument == null) {
                throw new Refused(type, type.getQualifiedName() + ": " + name(coder) + " gives " + formName
                        + " no exact type argument: Foy cannot tell which type it is for");
            }
            found.add(argument);
        }
        return found;
    }

    /** The type argument of {@code target} as a supertype of {@code from}, erased; {@code null} for no exact one. */
    private TypeMirror typeArgument(TypeMirror from, TypeElement target) {
        if (from instanceof DeclaredType declared && declared.asElement().equals(target)) {
            if (declared.getTypeArguments().isEmpty()) {
                return null;
            }
            TypeMirror argument = declared.getTypeArguments().getFirst();
            return argument.getKind() == TypeKind.DECLARED || argument.getKind() == TypeKind.ARRAY
                    ? types.erasure(argument) : null;
        }
        for (TypeMirror supertype : types.directSupertypes(from)) {
            TypeMirror argument = typeArgument(supertype, target);
            if (argument != null) {
                return argument;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- methods

    /**
     * The annotated methods of the class, then of its superclasses, but those a subclass overrides: such a method is
     * called only when it is annotated itself (section 4.8).
     */
    private List<EndpointModel.Method> methods() throws Refused {
        List<EndpointModel.Method> found = new ArrayList<>();
        List<ExecutableElement> below = new ArrayList<>();
        for (TypeElement current = type; current != null; current = superclass(current)) {
            List<ExecutableElement> declared = ElementFilter.methodsIn(current.getEnclosedElements());
            for (ExecutableElement method : declared) {
                if (below.stream().noneMatch(b -> elements.overrides(b, method, type))) {
                    readAnnotations(method, found);
                }
            }
            below.addAll(declared);
        }
        return found;
    }

    private static TypeElement superclass(TypeElement current) {
        return current.getSuperclass() instanceof DeclaredType d && d.getKind() == TypeKind.DECLARED
                ? (TypeElement) d.asElement() : null;
    }

    private void readAnnotations(ExecutableElement method, List<EndpointModel.Method> found) throws Refused {
        for (Kind kind : Kind.values()) {
            AnnotationMirror annotation = AnnotationReader.find(method, PKG + ANNOTATIONS.get(kind));
            if (annotation != null) {
                found.add(read(method, kind, annotation));
            }
        }
    }

    private EndpointModel.Method read(ExecutableElement method, Kind kind, AnnotationMirror annotation)
            throws Refused {
        String declaring = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();
        String label = declaring + "." + method.getSimpleName();
        if (!isAccessible(method)) {
            throw new Refused(method, label + ": the package of the endpoint cannot call it");
        }
        var signature = (ExecutableType) types.asMemberOf((DeclaredType) type.asType(), method);
        List<TypeMirror> parameterTypes = signature.getParameterTypes().stream().map(types::erasure).toList();
        TypeMirror returned = types.erasure(signature.getReturnType());
        requireNameable(method, label, parameterTypes);
        requireNameable(method, label, List.of(returned));
        long maxMessageSize = -1;
        List<EndpointModel.Parameter> parameters;
        if (kind == Kind.MESSAGE) {
            maxMessageSize = maxMessageSize(method, label, annotation);
            parameters = messageParameters(method, label, parameterTypes);
            requireSendable(method, label, returned);
        } else {
            String other = single.putIfAbsent(kind, label);
            if (other != null) {
                throw new Refused(method, label + ": only one method is annotated with @" + ANNOTATIONS.get(kind)
                        + ", and " + other + " is already");
            }
            parameters = parameters(method, label, kind, parameterTypes);
        }
        return new EndpointModel.Method(method.getSimpleName().toString(),
                method.getModifiers().contains(Modifier.STATIC) ? declaring : null, kind, maxMessageSize,
                name(returned), parameters);
    }

    /** Whether the companion, in the package of the endpoint, may use {@code element}, a method or a class. */
    private boolean isAccessible(Element element) {
        Set<Modifier> modifiers = element.getModifiers();
        PackageElement own = elements.getPackageOf(type);
        return modifiers.contains(Modifier.PUBLIC)
                || (!modifiers.contains(Modifier.PRIVATE) && elements.getPackageOf(element).equals(own));
    }

    /** Refuses a method with a type the companion could not write. */
    private void requireNameable(ExecutableElement method, String label, List<TypeMirror> signature) throws Refused {
        for (TypeMirror each : signature) {
            TypeMirror component = each;
            while (component instanceof ArrayType array) {
                component = array.getComponentType();
            }
            Element element = types.asElement(component);
            while (element instanceof TypeElement) {
                if (!isAccessible(element)) {
                    throw new Refused(method, label + ": the package of the endpoint cannot name " + name(each));
                }
                element = element.getEnclosingElement();
            }
        }
    }

    private long maxMessageSize(ExecutableElement method, String label, AnnotationMirror annotation) throws Refused {
        long size = (Long) AnnotationReader.values(annotation, env).get("maxMessageSize").getValue();
        if (size > Integer.MAX_VALUE) {
            throw new Refused(method, label + ": maxMessageSize is at most " + Integer.MAX_VALUE);
        }
        return size < 0 ? -1 : size;
    }

    /** The parameters of a method that is not for the messages: each is of a type of {@link #ROLES}, once. */
    private List<EndpointModel.Parameter> parameters(ExecutableElement method, String label, Kind kind,
                                                     List<TypeMirror> parameterTypes) throws Refused {
        var parameters = new ArrayList<EndpointModel.Parameter>();
        var seen = EnumSet.noneOf(Role.class);
        for (int i = 0; i < parameterTypes.size(); i++) {
            EndpointModel.Parameter known = pathOrRole(method, label, kind, i, parameterTypes.get(i), seen);
            if (known == null) {
                throw new Refused(method, label + ": @" + ANNOTATIONS.get(kind) + " takes " + TAKEN.get(kind)
                        + ", not " + name(parameterTypes.get(i)));
            }
            parameters.add(known);
        }
        if (kind == Kind.ERROR && !seen.contains(Role.THROWABLE)) {
            throw new Refused(method, label + ": @OnError needs a Throwable parameter");
        }
        return parameters;
    }

    /** The parameter {@code index} when it is a path parameter or of a type of {@link #ROLES}; {@code null} otherwise. */
    private EndpointModel.Parameter pathOrRole(ExecutableElement method, String label, Kind kind, int index,
                                               TypeMirror parameterType, Set<Role> seen) throws Refused {
        String typeName = name(parameterType);
        AnnotationMirror pathParam = AnnotationReader.find(method.getParameters().get(index), PATH_PARAM);
        if (pathParam != null) {
            if (path == null) {
                throw new Refused(method, label + ": a @ClientEndpoint has no path, so no @PathParam");
            }
            String variable = (String) AnnotationReader.values(pathParam, env).get(VALUE).getValue();
            if (!STRING.equals(typeName) && !isPrimitiveOrBoxed(parameterType)) {
                throw new Refused(method, label + ": a @PathParam is a String, a primitive or a boxed primitive, not "
                        + typeName);
            }
            if (parameterType.getKind().isPrimitive() && !path.variables().contains(variable)) {
                throw new Refused(method, label + ": the path has no variable '" + variable + "', and an "
                        + typeName + " cannot be null");
            }
            return new EndpointModel.Parameter(Role.PATH_PARAMETER, typeName, variable);
        }
        Role role = ROLES.get(kind).get(typeName);
        if (role == null) {
            return null;
        }
        if (!seen.add(role)) {
            throw new Refused(method, label + ": @" + ANNOTATIONS.get(kind) + " takes no " + typeName + " twice");
        }
        return new EndpointModel.Parameter(role, typeName, null);
    }

    /**
     * The parameters of a message method: besides the session and the path parameters, the message, and a
     * {@code boolean} beside it when the method takes the parts.
     */
    private List<EndpointModel.Parameter> messageParameters(ExecutableElement method, String label,
                                                            List<TypeMirror> parameterTypes) throws Refused {
        var parameters = new ArrayList<EndpointModel.Parameter>();
        var seen = EnumSet.noneOf(Role.class);
        List<Integer> others = new ArrayList<>();
        for (int i = 0; i < parameterTypes.size(); i++) {
            EndpointModel.Parameter known = pathOrRole(method, label, Kind.MESSAGE, i, parameterTypes.get(i), seen);
            if (known == null) {
                others.add(i);
            }
            parameters.add(known);
        }
        int message = message(others, parameterTypes);
        if (message < 0) {
            throw new Refused(method, label + ": @OnMessage needs one message parameter, and a boolean beside a "
                    + "String, a byte[] or a ByteBuffer to take its parts");
        }
        boolean partial = others.size() == 2;
        TypeMirror messageType = parameterTypes.get(message);
        for (int i : others) {
            parameters.set(i, new EndpointModel.Parameter(i == message ? Role.MESSAGE : Role.LAST,
                    name(parameterTypes.get(i)), null));
        }
        for (Native taken : nativeTypes(method, label, messageType, partial)) {
            String other = takers.putIfAbsent(taken, label);
            if (other != null) {
                throw new Refused(method, label + ": " + other + " already takes the " + taken + " messages");
            }
        }
        return parameters;
    }

    /** The index of the message among the parameters {@code others}; {@code -1} for no message, or no single one. */
    private static int message(List<Integer> others, List<TypeMirror> parameterTypes) {
        if (others.size() == 1) {
            return others.getFirst();
        }
        if (others.size() == 2) {
            int first = others.getFirst();
            int second = others.getLast();
            if (isPartOf(parameterTypes, first, second)) {
                return first;
            }
            if (isPartOf(parameterTypes, second, first)) {
                return second;
            }
        }
        return -1;
    }

    private static boolean isPartOf(List<TypeMirror> parameterTypes, int message, int last) {
        return parameterTypes.get(last).getKind() == TypeKind.BOOLEAN
                && PARTIAL_TYPES.contains(name(parameterTypes.get(message)));
    }

    /** The native types of the messages a parameter of {@code messageType} takes: the decoders come first. */
    private Set<Native> nativeTypes(ExecutableElement method, String label, TypeMirror messageType, boolean partial)
            throws Refused {
        var natives = EnumSet.noneOf(Native.class);
        if (!partial) {
            TypeMirror object = messageType.getKind().isPrimitive()
                    ? types.boxedClass(types.getPrimitiveType(messageType.getKind())).asType() : messageType;
            decoded.forEach((from, given) -> {
                if (given.stream().anyMatch(g -> types.isSameType(g, object))) {
                    natives.add(from);
                }
            });
        }
        if (natives.isEmpty()) {
            Native without = isPrimitiveOrBoxed(messageType) ? Native.TEXT : NATIVE_TYPES.get(name(messageType));
            if (without == null) {
                throw new Refused(method, label + ": no decoder of the endpoint gives a " + name(messageType));
            }
            natives.add(without);
        }
        return natives;
    }

    /** Refuses a message method whose return value the container could not send. */
    private void requireSendable(ExecutableElement method, String label, TypeMirror returned) throws Refused {
        if (returned.getKind() == TypeKind.VOID || isPrimitiveOrBoxed(returned)
                || PARTIAL_TYPES.contains(name(returned))
                || encoded.stream().anyMatch(e -> types.isAssignable(returned, e))) {
            return;
        }
        throw new Refused(method, label + ": no encoder of the endpoint takes a " + name(returned));
    }

    // ---------------------------------------------------------------- types

    private boolean isPrimitiveOrBoxed(TypeMirror candidate) {
        if (candidate.getKind().isPrimitive()) {
            return true;
        }
        try {
            types.unboxedType(candidate);
            return true;
        } catch (IllegalArgumentException _) {
            // not a boxed primitive
            return false;
        }
    }

    private static List<String> names(List<TypeMirror> mirrors) {
        return mirrors.stream().map(EndpointReader::name).toList();
    }

    /** The source name of an erased type, without the type annotations its {@code toString()} may show. */
    private static String name(TypeMirror mirror) {
        return switch (mirror) {
            case ArrayType array -> name(array.getComponentType()) + "[]";
            case DeclaredType declared -> ((TypeElement) declared.asElement()).getQualifiedName().toString();
            default -> mirror.getKind().name().toLowerCase(java.util.Locale.ROOT);
        };
    }
}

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

import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Kind;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Parameter;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Role;
import io.vidocq.jakartaee.foy.spi.gen.MethodReference;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import java.io.InputStream;
import java.io.Reader;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.AttributedElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads a {@code @ServerEndpoint} or a {@code @ClientEndpoint} class compiled without {@code foy-processor} from its class file, with the rules and
 * the refusals of the processor's {@code EndpointReader} (WEBSOCKET.md section 9.4, Jakarta WebSocket 2.2 chapter 4).
 * {@code EndpointReadersTest} holds the two together: change a rule in both.
 */
final class EndpointClassReader {

    private static final Map<Kind, Class<?>> ANNOTATIONS = new EnumMap<>(Map.of(Kind.OPEN, OnOpen.class,
            Kind.MESSAGE, OnMessage.class, Kind.CLOSE, OnClose.class, Kind.ERROR, OnError.class));

    /** What each kind of method takes besides the path parameters, by type; a message method: the session only. */
    private static final Map<Kind, Map<Class<?>, Role>> ROLES = new EnumMap<>(Map.of(
            Kind.OPEN, Map.of(Session.class, Role.SESSION, EndpointConfig.class, Role.CONFIG),
            Kind.MESSAGE, Map.of(Session.class, Role.SESSION),
            Kind.CLOSE, Map.of(Session.class, Role.SESSION, CloseReason.class, Role.CLOSE_REASON),
            Kind.ERROR, Map.of(Session.class, Role.SESSION, Throwable.class, Role.THROWABLE)));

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
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** What the container makes of a message without a decoder; the primitives and their boxes come from a text. */
    private static final Map<Class<?>, Native> NATIVE_TYPES = Map.of(String.class, Native.TEXT,
            Reader.class, Native.TEXT, byte[].class, Native.BINARY, ByteBuffer.class, Native.BINARY,
            InputStream.class, Native.BINARY, PongMessage.class, Native.PONG);
    /** What a method takes the parts of. */
    private static final Set<Class<?>> PARTIAL_TYPES = Set.of(String.class, byte[].class, ByteBuffer.class);

    /** A method a subclass declares, which may override one of a superclass. */
    private record Declared(MethodModel method, Class<?> by) {
    }

    /** An annotated method: its label in a refusal, and its types as the endpoint sees them, erased. */
    private record Annotated(MethodModel method, String label, MethodType type) {
    }

    private final Class<?> type;
    /** The types the encoders take. */
    private final List<Class<?>> encoded = new ArrayList<>();
    /** The descriptors of the types the decoders give, from each native type. */
    private final Map<Native, List<String>> decoded = new EnumMap<>(Map.of(Native.TEXT, new ArrayList<>(),
            Native.BINARY, new ArrayList<>()));
    /** The method that takes each native type. */
    private final Map<Native, String> takers = new EnumMap<>(Native.class);
    private final Map<Kind, String> single = new EnumMap<>(Kind.class);
    private final List<EndpointDescriptor.Method> described = new ArrayList<>();
    private final List<MethodReference> references = new ArrayList<>();
    /** The variables of the path, {@code null} for a client endpoint, which has none. */
    private Set<String> variables;

    private EndpointClassReader(Class<?> type) {
        this.type = type;
    }

    /** Whether the container takes {@code type}: a public concrete class with {@code annotation}. */
    static boolean isDeployable(Class<?> type, Class<? extends java.lang.annotation.Annotation> annotation) {
        if (type.isPrimitive() || type.isArray() || type.isEnum() || type.isRecord()
                || (type.getModifiers() & Modifier.ABSTRACT) != 0) {
            return false;
        }
        for (Class<?> each = type; each != null; each = each.getEnclosingClass()) {
            if ((each.getModifiers() & Modifier.PUBLIC) == 0) {
                return false;
            }
        }
        try {
            return find(TypeArguments.classFile(type), annotation).isPresent();
        } catch (IllegalStateException | IllegalArgumentException _) {
            return false; // no class file, or not one this JDK reads: nothing says what its methods are
        }
    }

    /**
     * What {@code annotation} and the methods of {@code type}, {@link #isDeployable}, say in its class file.
     *
     * @throws DeploymentException when it breaks a rule of the specification, or names a class that is not there
     */
    static EndpointClass read(Class<?> type, Class<? extends java.lang.annotation.Annotation> annotation)
            throws DeploymentException {
        try {
            return new EndpointClassReader(type).read(annotation);
        } catch (IllegalStateException | IllegalArgumentException | TypeNotPresentException e) {
            throw new DeploymentException(name(type) + ": " + e.getMessage(), e);
        }
    }

    private EndpointClass read(Class<?> annotationType) throws DeploymentException {
        Annotation annotation = find(TypeArguments.classFile(type), annotationType).orElseThrow();
        String path = null;
        if (annotationType == ServerEndpoint.class) {
            path = value(annotation, "value") instanceof AnnotationValue.OfString s ? s.stringValue() : "";
            variables = PathTemplate.parse(path).variables();
        }
        List<Class<?>> encoders = classes(annotation, "encoders");
        List<Class<?>> decoders = classes(annotation, "decoders");
        for (Class<?> encoder : encoders) {
            encoded.addAll(resolve(Coders.encodedTypes(encoder), encoder));
        }
        for (Class<?> decoder : decoders) {
            decoded.get(Native.TEXT).addAll(Coders.decodedFromText(decoder));
            decoded.get(Native.BINARY).addAll(Coders.decodedFromBinary(decoder));
        }
        Class<?> configurator = value(annotation, "configurator") instanceof AnnotationValue.OfClass c
                ? resolve(List.of(c.classSymbol().descriptorString()), type).getFirst()
                : null;
        readMethods();
        return new EndpointClass(new EndpointDescriptor(path, strings(annotation, "subprotocols"), encoders, decoders,
                isDefault(configurator) ? null : configurator, described),
                List.copyOf(references));
    }

    private static boolean isDefault(Class<?> configurator) {
        return configurator == ServerEndpointConfig.Configurator.class
                || configurator == ClientEndpointConfig.Configurator.class;
    }

    // ---------------------------------------------------------------- annotations and types

    private static Optional<Annotation> find(AttributedElement element, Class<?> annotation) {
        return element.findAttribute(Attributes.runtimeVisibleAnnotations())
                .flatMap(all -> find(all.annotations(), annotation));
    }

    private static Optional<Annotation> find(List<Annotation> all, Class<?> annotation) {
        return all.stream().filter(a -> a.classSymbol().descriptorString().equals(annotation.descriptorString()))
                .findFirst();
    }

    /** The value of an element; {@code null} for one the source leaves out, which a class file does not hold. */
    private static AnnotationValue value(Annotation annotation, String element) {
        return annotation.elements().stream().filter(e -> e.name().equalsString(element)).findFirst()
                .map(e -> e.value()).orElse(null);
    }

    private static List<AnnotationValue> values(Annotation annotation, String element) {
        return value(annotation, element) instanceof AnnotationValue.OfArray array ? array.values() : List.of();
    }

    private static List<String> strings(Annotation annotation, String element) {
        return values(annotation, element).stream()
                .map(v -> ((AnnotationValue.OfString) v).stringValue()).toList();
    }

    private List<Class<?>> classes(Annotation annotation, String element) {
        return resolve(values(annotation, element).stream()
                .map(v -> ((AnnotationValue.OfClass) v).classSymbol().descriptorString()).toList(), type);
    }

    /** The classes of {@code descriptors}, as {@code from} sees them; none is initialized. */
    private static List<Class<?>> resolve(Iterable<String> descriptors, Class<?> from) {
        return methodType(String.join("", descriptors), "V", from).parameterList();
    }

    private static MethodType methodType(String parameters, String returned, Class<?> from) {
        return MethodType.fromMethodDescriptorString("(" + parameters + ")" + returned, from.getClassLoader());
    }

    /** The source name of a class, as a compile error gives it. */
    private static String name(Class<?> named) {
        String canonical = named.getCanonicalName();
        return canonical == null ? named.getName() : canonical;
    }

    // ---------------------------------------------------------------- methods

    /**
     * Reads the annotated methods of the class, then of its superclasses, but those a subclass overrides: such a
     * method is called only when it is annotated itself (section 4.8).
     */
    private void readMethods() throws DeploymentException {
        List<Declared> below = new ArrayList<>();
        Map<String, String> bindings = TypeArguments.ownBounds(type);
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            ClassModel model = TypeArguments.classFile(current);
            List<Declared> declared = new ArrayList<>();
            for (MethodModel method : model.methods()) {
                if (isVisibilityBridge(method)) {
                    continue;
                }
                var each = new Declared(method, current);
                declared.add(each);
                // The compiler copies the annotations of a method to its bridge, which is not another method.
                if ((method.flags().flagsMask() & ClassFile.ACC_SYNTHETIC) == 0
                        && below.stream().noneMatch(b -> overrides(b, each))) {
                    readAnnotations(each, bindings);
                }
            }
            below.addAll(declared);
            bindings = TypeArguments.superclassBindings(model, current.getSuperclass(), bindings);
        }
    }

    /**
     * Whether {@code method} is what the compiler adds to a public class for a public method of a superclass that is
     * not: it calls that method and overrides nothing. The bridge of a generic method calls its own class instead.
     */
    private static boolean isVisibilityBridge(MethodModel method) {
        return (method.flags().flagsMask() & ClassFile.ACC_BRIDGE) != 0
                && method.code().stream().flatMap(CodeModel::elementStream)
                .anyMatch(e -> e instanceof InvokeInstruction call && call.opcode() == Opcode.INVOKESPECIAL);
    }

    private static boolean overrides(Declared below, Declared above) {
        int flags = above.method().flags().flagsMask();
        boolean visible = (flags & (ClassFile.ACC_PUBLIC | ClassFile.ACC_PROTECTED)) != 0
                || ((flags & ClassFile.ACC_PRIVATE) == 0 && samePackage(above.by(), below.by()));
        return visible && (flags & ClassFile.ACC_STATIC) == 0
                && (below.method().flags().flagsMask() & (ClassFile.ACC_STATIC | ClassFile.ACC_PRIVATE)) == 0
                && below.method().methodName().equals(above.method().methodName())
                && below.method().methodType().equals(above.method().methodType());
    }

    private static boolean samePackage(Class<?> one, Class<?> other) {
        return one.getPackageName().equals(other.getPackageName());
    }

    private void readAnnotations(Declared declared, Map<String, String> bindings) throws DeploymentException {
        for (Kind kind : Kind.values()) {
            Optional<Annotation> annotation = find(declared.method(), ANNOTATIONS.get(kind));
            if (annotation.isPresent()) {
                read(declared, kind, annotation.get(), bindings);
            }
        }
    }

    private void read(Declared declared, Kind kind, Annotation annotation, Map<String, String> bindings)
            throws DeploymentException {
        MethodModel method = declared.method();
        String name = method.methodName().stringValue();
        String label = name(declared.by()) + "." + name;
        if (!isAccessible(method.flags().flagsMask(), declared.by())) {
            throw new DeploymentException(label + ": the package of the endpoint cannot call it");
        }
        List<String> erased = TypeArguments.erasedSignature(method, bindings);
        MethodType seen = methodType(String.join("", erased.subList(0, erased.size() - 1)), erased.getLast(), type);
        for (Class<?> each : seen.parameterList()) {
            requireNameable(label, each);
        }
        requireNameable(label, seen.returnType());
        var annotated = new Annotated(method, label, seen);
        long maxMessageSize = -1;
        List<Parameter> parameters;
        if (kind == Kind.MESSAGE) {
            maxMessageSize = maxMessageSize(label, annotation);
            parameters = messageParameters(annotated);
            requireSendable(annotated);
        } else {
            String other = single.putIfAbsent(kind, label);
            if (other != null) {
                throw new DeploymentException(label + ": only one method is annotated with "
                        + annotationName(kind) + ", and " + other + " is already");
            }
            parameters = parameters(annotated, kind);
        }
        described.add(new EndpointDescriptor.Method(name, kind, maxMessageSize, seen.returnType(), parameters));
        references.add(new MethodReference(declared.by(), name,
                MethodType.fromMethodDescriptorString(method.methodType().stringValue(),
                        declared.by().getClassLoader()),
                (method.flags().flagsMask() & ClassFile.ACC_STATIC) != 0));
    }

    private static String annotationName(Kind kind) {
        return "@" + ANNOTATIONS.get(kind).getSimpleName();
    }

    /** Whether the package of the endpoint may use what {@code owner} declares, or is, with {@code flags}. */
    private boolean isAccessible(int flags, Class<?> owner) {
        return (flags & ClassFile.ACC_PUBLIC) != 0
                || ((flags & ClassFile.ACC_PRIVATE) == 0 && samePackage(owner, type));
    }

    /** Refuses a type a companion could not write: the endpoint is refused whatever compiles it. */
    private void requireNameable(String label, Class<?> each) throws DeploymentException {
        Class<?> component = each;
        while (component.isArray()) {
            component = component.getComponentType();
        }
        for (Class<?> named = component; named != null; named = named.getEnclosingClass()) {
            if (!isAccessible(named.getModifiers(), named)) {
                throw new DeploymentException(label + ": the package of the endpoint cannot name " + name(each));
            }
        }
    }

    private static long maxMessageSize(String label, Annotation annotation) throws DeploymentException {
        long size = value(annotation, "maxMessageSize") instanceof AnnotationValue.OfLong l ? l.longValue() : -1;
        if (size > Integer.MAX_VALUE) {
            throw new DeploymentException(label + ": maxMessageSize is at most " + Integer.MAX_VALUE);
        }
        return size < 0 ? -1 : size;
    }

    // ---------------------------------------------------------------- parameters

    /** The parameters of a method that is not for the messages: each is of a type of {@link #ROLES}, once. */
    private List<Parameter> parameters(Annotated method, Kind kind) throws DeploymentException {
        var parameters = new ArrayList<Parameter>();
        var seen = EnumSet.noneOf(Role.class);
        for (int i = 0; i < method.type().parameterCount(); i++) {
            Parameter known = pathOrRole(method, kind, i, seen);
            if (known == null) {
                throw new DeploymentException(method.label() + ": " + annotationName(kind) + " takes "
                        + TAKEN.get(kind) + ", not " + name(method.type().parameterType(i)));
            }
            parameters.add(known);
        }
        if (kind == Kind.ERROR && !seen.contains(Role.THROWABLE)) {
            throw new DeploymentException(method.label() + ": @OnError needs a Throwable parameter");
        }
        return parameters;
    }

    /** The parameter {@code index} when it is a path parameter or of a type of {@link #ROLES}; {@code null} otherwise. */
    private Parameter pathOrRole(Annotated method, Kind kind, int index, Set<Role> seen) throws DeploymentException {
        Class<?> parameterType = method.type().parameterType(index);
        Optional<String> variable = pathVariable(method.method(), index);
        if (variable.isPresent()) {
            if (variables == null) {
                throw new DeploymentException(method.label() + ": a @ClientEndpoint has no path, so no @PathParam");
            }
            if (parameterType != String.class && !TextValues.isBuiltFromText(parameterType)) {
                throw new DeploymentException(method.label() + ": a @PathParam is a String, a primitive or a boxed "
                        + "primitive, not " + name(parameterType));
            }
            if (parameterType.isPrimitive() && !variables.contains(variable.get())) {
                throw new DeploymentException(method.label() + ": the path has no variable '" + variable.get()
                        + "', and an " + name(parameterType) + " cannot be null");
            }
            return new Parameter(Role.PATH_PARAMETER, parameterType, variable.get());
        }
        Role role = ROLES.get(kind).get(parameterType);
        if (role == null) {
            return null;
        }
        if (!seen.add(role)) {
            throw new DeploymentException(method.label() + ": " + annotationName(kind) + " takes no "
                    + name(parameterType) + " twice");
        }
        return new Parameter(role, parameterType, null);
    }

    private static Optional<String> pathVariable(MethodModel method, int index) {
        return method.findAttribute(Attributes.runtimeVisibleParameterAnnotations())
                .flatMap(all -> find(all.parameterAnnotations().get(index), PathParam.class))
                .map(a -> ((AnnotationValue.OfString) value(a, "value")).stringValue());
    }

    /**
     * The parameters of a message method: besides the session and the path parameters, the message, and a
     * {@code boolean} beside it when the method takes the parts.
     */
    private List<Parameter> messageParameters(Annotated method) throws DeploymentException {
        var parameters = new ArrayList<Parameter>();
        var seen = EnumSet.noneOf(Role.class);
        List<Integer> others = new ArrayList<>();
        for (int i = 0; i < method.type().parameterCount(); i++) {
            Parameter known = pathOrRole(method, Kind.MESSAGE, i, seen);
            if (known == null) {
                others.add(i);
            }
            parameters.add(known);
        }
        int message = message(others, method.type());
        if (message < 0) {
            throw new DeploymentException(method.label() + ": @OnMessage needs one message parameter, and a boolean "
                    + "beside a String, a byte[] or a ByteBuffer to take its parts");
        }
        for (int i : others) {
            parameters.set(i, new Parameter(i == message ? Role.MESSAGE : Role.LAST, method.type().parameterType(i),
                    null));
        }
        for (Native taken : nativeTypes(method.label(), method.type().parameterType(message), others.size() == 2)) {
            String other = takers.putIfAbsent(taken, method.label());
            if (other != null) {
                throw new DeploymentException(method.label() + ": " + other + " already takes the " + taken
                        + " messages");
            }
        }
        return parameters;
    }

    /** The index of the message among the parameters {@code others}; {@code -1} for no message, or no single one. */
    private static int message(List<Integer> others, MethodType method) {
        if (others.size() == 1) {
            return others.getFirst();
        }
        if (others.size() == 2) {
            int first = others.getFirst();
            int second = others.getLast();
            if (isPartOf(method, first, second)) {
                return first;
            }
            if (isPartOf(method, second, first)) {
                return second;
            }
        }
        return -1;
    }

    private static boolean isPartOf(MethodType method, int message, int last) {
        return method.parameterType(last) == boolean.class && PARTIAL_TYPES.contains(method.parameterType(message));
    }

    /** The native types of the messages a parameter of {@code messageType} takes: the decoders come first. */
    private Set<Native> nativeTypes(String label, Class<?> messageType, boolean partial) throws DeploymentException {
        var natives = EnumSet.noneOf(Native.class);
        if (!partial) {
            String object = TextValues.boxed(messageType).descriptorString();
            decoded.forEach((from, given) -> {
                if (given.contains(object)) {
                    natives.add(from);
                }
            });
        }
        if (natives.isEmpty()) {
            Native without = TextValues.isBuiltFromText(messageType) ? Native.TEXT : NATIVE_TYPES.get(messageType);
            if (without == null) {
                throw new DeploymentException(label + ": no decoder of the endpoint gives a " + name(messageType));
            }
            natives.add(without);
        }
        return natives;
    }

    /** Refuses a message method whose return value the container could not send. */
    private void requireSendable(Annotated method) throws DeploymentException {
        Class<?> returned = method.type().returnType();
        if (returned != void.class && !TextValues.isBuiltFromText(returned) && !PARTIAL_TYPES.contains(returned)
                && encoded.stream().noneMatch(e -> e.isAssignableFrom(returned))) {
            throw new DeploymentException(method.label() + ": no encoder of the endpoint takes a " + name(returned));
        }
    }
}

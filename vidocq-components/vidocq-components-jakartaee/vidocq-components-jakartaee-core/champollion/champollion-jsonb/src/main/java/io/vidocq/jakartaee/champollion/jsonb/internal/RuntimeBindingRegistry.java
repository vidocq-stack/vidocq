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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonGenerator;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Registry of {@link BindingWriter}s resolved the first time a type is seen.
 *
 * <p>Cache: {@link ClassValue} to amortize reflection cost. For parameterized
 * types (generic collections, M4.3), a {@code ConcurrentHashMap<Type, ...>}
 * will be added alongside it.</p>
 */
final class RuntimeBindingRegistry {

    /** The value of a JSON-B format annotation that asks for the default format. */
    private static final String DEFAULT_FORMAT = "##default";

    private final String defaultDateFormat;
    private final boolean writeNullValues;
    private final String binaryDataStrategy;
    private final PropertyNames propertyNames;
    private final String propertyOrderStrategy;
    private final jakarta.json.bind.config.PropertyVisibilityStrategy propertyVisibilityStrategy;
    private final java.util.Locale configLocale;
    @SuppressWarnings("rawtypes")
    private final java.util.Map<Class<?>, jakarta.json.bind.adapter.JsonbAdapter> globalAdapters = new java.util.LinkedHashMap<>();
    @SuppressWarnings("rawtypes")
    private final java.util.Map<Class<?>, jakarta.json.bind.serializer.JsonbSerializer> globalSerializers = new java.util.LinkedHashMap<>();
    private final ChampollionSerializationContext serContext = new ChampollionSerializationContext(this);
    /** The CDI instances this registry obtained through {@code CDI.current()}, destroyed when its Jsonb closes. */
    private final CdiResolver.Handles cdiHandles = new CdiResolver.Handles();

    /** Destroys the CDI instances this registry obtained. */
    void closeCdiInstances() {
        cdiHandles.destroy();
    }

    /** The context this registry gives the {@code JsonbSerializer}s it calls, generated bindings included. */
    jakarta.json.bind.serializer.SerializationContext serializationContext() {
        return serContext;
    }

    /** The adapters registered with {@code JsonbConfig.withAdapters}, by their {@code Original} type. */
    @SuppressWarnings("rawtypes")
    void setGlobalAdapters(java.util.Map<Class<?>, jakarta.json.bind.adapter.JsonbAdapter> map) {
        this.globalAdapters.clear();
        if (map != null) this.globalAdapters.putAll(map);
    }

    @SuppressWarnings("rawtypes")
    void setGlobalSerializers(java.util.Map<Class<?>, jakarta.json.bind.serializer.JsonbSerializer> map) {
        this.globalSerializers.clear();
        if (map != null) this.globalSerializers.putAll(map);
    }

    /**
     * The generated bindings of the application. A type that has one is written by it wherever it appears: as the
     * root, as an element of a collection, as a map value or as a member of another object. Set before the first
     * write, since the per-class writers are cached. Vidocq/vidocq#382.
     */
    private StaticBindings staticBindings = StaticBindings.EMPTY;

    void setStaticBindings(StaticBindings bindings) {
        this.staticBindings = bindings == null ? StaticBindings.EMPTY : bindings;
    }

    RuntimeBindingRegistry() {
        this(null, false, null, null, null, null, null);
    }

    RuntimeBindingRegistry(String defaultDateFormat, boolean writeNullValues) {
        this(defaultDateFormat, writeNullValues, null, null, null, null, null);
    }

    RuntimeBindingRegistry(String defaultDateFormat, boolean writeNullValues, String binaryDataStrategy) {
        this(defaultDateFormat, writeNullValues, binaryDataStrategy, null, null, null, null);
    }

    RuntimeBindingRegistry(String defaultDateFormat, boolean writeNullValues, String binaryDataStrategy,
                           PropertyNames propertyNames, String propertyOrderStrategy,
                           jakarta.json.bind.config.PropertyVisibilityStrategy propertyVisibilityStrategy) {
        this(defaultDateFormat, writeNullValues, binaryDataStrategy, propertyNames, propertyOrderStrategy, propertyVisibilityStrategy, null);
    }

    RuntimeBindingRegistry(String defaultDateFormat, boolean writeNullValues, String binaryDataStrategy,
                           PropertyNames propertyNames, String propertyOrderStrategy,
                           jakarta.json.bind.config.PropertyVisibilityStrategy propertyVisibilityStrategy,
                           java.util.Locale configLocale) {
        this.defaultDateFormat = defaultDateFormat;
        this.writeNullValues = writeNullValues;
        this.binaryDataStrategy = binaryDataStrategy;
        this.propertyNames = propertyNames == null ? PropertyNames.UNCHANGED : propertyNames;
        this.propertyOrderStrategy = propertyOrderStrategy;
        this.propertyVisibilityStrategy = propertyVisibilityStrategy;
        this.configLocale = configLocale;
    }

    private final OwnedClassCache<BindingWriter> cache = new OwnedClassCache<>(this::resolveClass);

    /**
     * The per-class caches of this registry, which it reaches weakly: the {@code Jsonb} that owns it holds them
     * (BUG-20261210-106).
     */
    List<Object> classCaches() {
        return List.of(cache.owned(), subtypeWriters.owned(), classWriters.owned());
    }

    /**
     * The classes whose writer is being built, by any thread. A member whose type names one of them gets a writer
     * resolved at its first use: a type that holds itself ({@code record Node(List<Node> children)}) would otherwise
     * resolve its own writer again before the first resolution is cached, and overflow the stack (BUG-20261101-01).
     * A class another thread is building only makes a member lazy for nothing.
     */
    private final java.util.Set<Class<?>> resolving = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The writer of the raw class {@code type}, computed once per class by {@link #cache}. */
    private BindingWriter resolveClass(Class<?> type) {
        boolean added = resolving.add(type);
        try {
            return resolveClassNow(type);
        } finally {
            if (added) resolving.remove(type);
        }
    }

    /** The writer of a member of type {@code t}: lazy when {@code t} names a class whose writer is being built. */
    private BindingWriter memberWriter(Type t) {
        if (!GenericTypes.mentionsAny(t, resolving)) return writerFor(t);
        var resolved = new java.util.concurrent.atomic.AtomicReference<BindingWriter>();
        return (g, value) -> {
            BindingWriter w = resolved.get();
            if (w == null) {
                w = writerFor(t);
                resolved.set(w);
            }
            w.write(g, value);
        };
    }

    private BindingWriter resolveClassNow(Class<?> type) {
        // Static-first, as at the root: a generated binding replaces the introspective writer of its type.
        @SuppressWarnings("rawtypes")
        JsonbBinding staticBinding = staticBindings.get(type);
        if (staticBinding != null) {
            return (g, value) -> staticBinding.write(g, value, serContext);
        }
        Class<?> bearer = codecBearer(type);
        if (bearer != null) return guardedCodec(bearer, () -> mappingWriter(type));
        return mappingWriter(type);
    }

    /** The mapping of {@code type} when it has neither a generated binding nor a type-level codec. */
    private BindingWriter mappingWriter(Class<?> type) {
        BindingWriter built = Builtins.lookup(type);
        if (built != null) return built;
        // A constant with a body is of a subclass of its enum, which isEnum() denies (BUG-20261210-119).
        if (Enum.class.isAssignableFrom(type)) return Builtins.ENUM;
        if (type == Number.class) return dynamicWriter();   // abstract → resolve by runtime value
        if (Modifier.isAbstract(type.getModifiers()) && !type.isInterface()
                && !java.util.Map.class.isAssignableFrom(type)
                && !java.util.Collection.class.isAssignableFrom(type)) {
            return dynamicWriter();
        }
        // M4.5: polymorphism — if @JsonbTypeInfo is present (on the class or a
        // supertype), emit a discriminant member before the concrete type members.
        var info = findTypeInfo(type);
        if (info != null) return polymorphicWriter(info);
        if (type.isRecord()) return resolveRecord(type);
        if (type.isPrimitive()) {
            // Boxed by the caller; we should not reach this path except in odd cases.
            return cache.get(boxOf(type));
        }
        if (java.util.Map.class.isAssignableFrom(type)) {
            return mapWriter(dynamicWriter());
        }
        if (java.util.Collection.class.isAssignableFrom(type)) {
            return collectionWriter(dynamicWriter());
        }
        if (type == java.util.Optional.class) {
            return optionalWriter(dynamicWriter());
        }
        return resolvePojo(type);
    }

    BindingWriter writerFor(Type t) {
        if (t == null) return dynamicWriter();
        // Registered global adapter or serializer for this type: short-circuit.
        var configured = configuredWriterFor(rawOf(t));
        if (configured != null) return configured;
        if (t instanceof Class<?> c) {
            if (c.isArray()) return arrayWriter(c.getComponentType());
            if (c == Object.class) return dynamicWriter();
            if (c.isInterface() && !java.util.Map.class.isAssignableFrom(c)
                    && !java.util.Collection.class.isAssignableFrom(c) && !declaresCustomisation(c, jakarta.json.bind.annotation.JsonbTypeSerializer.class)) {
                // Generic interface (e.g. TypeContainer<T>): defer to runtime via the concrete class.
                return dynamicWriter();
            }
            return cache.get(c);
        }
        if (t instanceof java.lang.reflect.ParameterizedType p) return parameterizedWriter(p);
        if (t instanceof java.lang.reflect.GenericArrayType ga) {
            return arrayWriter(rawOf(ga.getGenericComponentType()));
        }
        if (t instanceof java.lang.reflect.TypeVariable<?> || t instanceof java.lang.reflect.WildcardType) {
            return dynamicWriter();
        }
        return cache.get(rawOf(t));
    }

    /**
     * The writer of the adapter, else of the serializer, the configuration registers for {@code raw}; {@code null}
     * when it registers neither.
     */
    private BindingWriter configuredWriterFor(Class<?> raw) {
        var adapterWriter = adapterWriterFor(raw);
        return adapterWriter != null ? adapterWriter : serializerWriterFor(raw);
    }

    /**
     * Looks up a global adapter registered via {@code JsonbConfig.withAdapters}
     * whose {@code Original} type is assignable from {@code raw}. Returns a writer
     * that invokes {@code adaptToJson} and then delegates to the writer for the
     * {@code Adapted} type.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private BindingWriter adapterWriterFor(Class<?> raw) {
        if (globalAdapters.isEmpty() || raw == null || raw == Object.class) return null;
        final jakarta.json.bind.adapter.JsonbAdapter adapter = registeredFor(globalAdapters, raw,
                RuntimeBindingRegistry::codecBearer);
        if (adapter == null) return null;
        java.lang.reflect.Type adaptedGeneric = findAdaptedGenericType(adapter.getClass());
        BindingWriter inner = writerForGeneric(adaptedGeneric);
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            Object call = CodecCalls.enter(adapter, adapter.getClass(), value);
            try {
                writeAdapted(g, adapter, value, inner);
            } finally {
                CodecCalls.exit(call);
            }
        };
    }

    /** Writes what {@code adapter} makes of {@code value} with {@code inner}. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void writeAdapted(JsonGenerator g, jakarta.json.bind.adapter.JsonbAdapter adapter, Object value,
                                     BindingWriter inner) {
        Object adapted;
        try { adapted = adapter.adaptToJson(value); }
        catch (Exception ex) { throw new JsonbException("Adapter failure on toJson: " + ex.getMessage(), ex); }
        if (adapted == null) g.writeNull();
        else inner.write(g, adapted);
    }

    /** Variant of {@link #writerFor(Type)} without the adapter short-circuit, to avoid infinite recursion. */
    private BindingWriter writerForRaw(Class<?> c) {
        if (c == null || c == Object.class) return dynamicWriter();
        if (c.isArray()) return arrayWriter(c.getComponentType());
        return cache.get(c);
    }

    /**
     * Looks up a registered global {@code JsonbSerializer} whose {@code T} type
     * is assignable from {@code raw}. Returns a writer that invokes
     * {@code serialize(value, gen, ctx)}.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private BindingWriter serializerWriterFor(Class<?> raw) {
        if (globalSerializers.isEmpty() || raw == null || raw == Object.class) return null;
        final jakarta.json.bind.serializer.JsonbSerializer ser = registeredFor(globalSerializers, raw,
                RuntimeBindingRegistry::codecBearer);
        if (ser == null) return null;
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            Object call = CodecCalls.enter(ser, ser.getClass(), value);
            try {
                ser.serialize(value, g, serContext);
            } finally {
                CodecCalls.exit(call);
            }
        };
    }

    /**
     * The value registered for {@code raw}: its exact type first, then the first assignable one. A registration for a
     * supertype gives way to the codec of the type {@code bearerOf} gives for {@code raw}, the type that declares the
     * codec {@code raw} takes ({@code null} when none), when it is more specific than the registered type: the
     * configuration's codec for {@code Object} does not replace a masking {@code @JsonbTypeSerializer}
     * (BUG-20261210-105). The bearer is looked for only past an exact registration: one for the class itself writes a
     * class that inherits two codecs, which {@code codecBearer} refuses (BUG-20261210-118).
     */
    static <V> V registeredFor(java.util.Map<Class<?>, V> registry, Class<?> raw,
                               java.util.function.UnaryOperator<Class<?>> bearerOf) {
        V direct = registry.get(raw);
        if (direct != null) return direct;
        for (var entry : registry.entrySet()) {
            Class<?> registered = entry.getKey();
            if (registered.isAssignableFrom(raw)) {
                Class<?> bearer = bearerOf.apply(raw);
                if (bearer == null || bearer.isAssignableFrom(registered)) return entry.getValue();
            }
        }
        return null;
    }

    /** Writer for {@code @JsonbTypeSerializer} on a record component / Method / Field. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    java.util.Optional<BindingWriter> customSerializerWriter(java.lang.reflect.AnnotatedElement member,
                                                             java.lang.reflect.Field underlying) {
        var ann = member == null ? null : member.getAnnotation(jakarta.json.bind.annotation.JsonbTypeSerializer.class);
        if (ann == null && underlying != null) {
            ann = underlying.getAnnotation(jakarta.json.bind.annotation.JsonbTypeSerializer.class);
        }
        if (ann == null) return java.util.Optional.empty();
        var serClass = ann.value();
        var ser = serializerOf(serClass);
        return java.util.Optional.of((g, value) -> {
            if (value == null) { g.writeNull(); return; }
            Object call = CodecCalls.enter(ser, serClass, value);
            try {
                ser.get().serialize(value, g, serContext);
            } finally {
                CodecCalls.exit(call);
            }
        });
    }

    /** The instances of {@code serClass}: §5, the container's when one is available, otherwise one created. */
    @SuppressWarnings("rawtypes")
    private java.util.function.Supplier<? extends jakarta.json.bind.serializer.JsonbSerializer> serializerOf(
            Class<? extends jakarta.json.bind.serializer.JsonbSerializer> serClass) {
        try {
            return CdiResolver.supplier(serClass, cdiHandles);
        } catch (ReflectiveOperationException e) {
            throw new JsonbException("Cannot instantiate JsonbSerializer " + serClass, e);
        }
    }

    /**
     * The writer {@code type} declares itself with {@code @JsonbTypeAdapter} or {@code @JsonbTypeSerializer} (JSON-B
     * 3.0 §4.7.1, §4.7.2), or {@code null} when it declares none: it writes the type wherever it appears, as the root,
     * a member or an element, unless the member carries its own (BUG-20261210-23, BUG-20261210-24).
     */
    private BindingWriter declaredWriter(Class<?> type) {
        return adapterWriterFromAnnotation(type.getAnnotation(jakarta.json.bind.annotation.JsonbTypeAdapter.class))
                .or(() -> customSerializerWriter(type, null))
                .orElse(null);
    }

    /** Whether {@code type} carries {@code @JsonbTypeAdapter} or {@code codec}, its serializer or deserializer. */
    static boolean declaresCustomisation(Class<?> type, Class<? extends java.lang.annotation.Annotation> codec) {
        return type.isAnnotationPresent(jakarta.json.bind.annotation.JsonbTypeAdapter.class)
                || type.isAnnotationPresent(codec);
    }

    /**
     * The type that writes a value of a class by the codec it declares, or why none can: {@code type} is
     * {@code null} when the class takes no codec, or when {@code ambiguity} says it inherits two.
     */
    private record Bearer(Class<?> type, String ambiguity) {
        static final Bearer NONE = new Bearer(null, null);
    }

    /** {@link #findCodecBearer} of each class, computed once: the values are supertypes of the class, nothing more. */
    private static final ClassValue<Bearer> CODEC_BEARERS = new ClassValue<>() {
        @Override
        protected Bearer computeValue(Class<?> type) {
            return findCodecBearer(type);
        }
    };

    /**
     * The type whose {@code @JsonbTypeAdapter} or {@code @JsonbTypeSerializer} writes a value of class {@code type}, or
     * {@code null}: the class itself when it declares one; for a concrete class, else, the nearest superclass, then
     * the closest interface, at any depth, that declares one (BUG-20261210-104). An interface or an abstract class
     * takes only its own: the class of the value it holds may declare a closer one.
     *
     * @throws JsonbException when the class inherits a codec from two interfaces neither of which extends the other:
     *                        the first one listed won, and the other, which may hide what the first writes, was ignored
     *                        (BUG-20261210-118)
     */
    static Class<?> codecBearer(Class<?> type) {
        Bearer bearer = CODEC_BEARERS.get(type);
        if (bearer.ambiguity() != null) throw new JsonbException(bearer.ambiguity());
        return bearer.type();
    }

    /**
     * Whether {@code type} is written by a codec it declares or inherits, or read by a deserializer it declares. A class
     * that inherits two codecs takes one too: the runtime refuses to write it, a generated binding must not either.
     */
    static boolean takesTypeCodec(Class<?> type) {
        Bearer bearer = CODEC_BEARERS.get(type);
        return bearer.type() != null || bearer.ambiguity() != null
                || declaresCustomisation(type, jakarta.json.bind.annotation.JsonbTypeDeserializer.class);
    }

    /** {@link #findHeldTypeCodec} of each class, computed once. */
    private static final ClassValue<Boolean> HOLDS_TYPE_CODEC = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return findHeldTypeCodec(type);
        }
    };

    /**
     * Whether the record or the bean {@code type} holds, through its components, fields and getters and the containers,
     * records and beans they name, an enum, a record or a bean that takes a codec: its generated binding writes such an
     * enum by its name and calls the binding of such a record or bean directly, past the codec. A binding compiled
     * while the codec did not exist yet, a jar out of step, would write what the codec hides (BUG-20261210-109).
     */
    static boolean holdsTypeCodec(Class<?> type) {
        return HOLDS_TYPE_CODEC.get(type);
    }

    private static boolean findHeldTypeCodec(Class<?> type) {
        if (!holdsMembers(type)) return false;
        var seen = new java.util.HashSet<Class<?>>();
        seen.add(type);
        var todo = new java.util.ArrayDeque<Type>();
        addMembers(type, todo);
        while (!todo.isEmpty()) {
            Type t = todo.poll();
            if (t instanceof java.lang.reflect.ParameterizedType p) {
                todo.add(p.getRawType());
                todo.addAll(List.of(p.getActualTypeArguments()));
            } else if (t instanceof java.lang.reflect.GenericArrayType a) {
                todo.add(a.getGenericComponentType());
            } else if (t instanceof java.lang.reflect.WildcardType w) {
                todo.addAll(List.of(w.getUpperBounds()));
            } else if (t instanceof Class<?> c && c.isArray()) {
                todo.add(c.getComponentType());
            } else if (t instanceof Class<?> c && (c.isEnum() || holdsMembers(c)) && seen.add(c)) {
                if (takesTypeCodec(c)) return true;
                addMembers(c, todo);
            }
        }
        return false;
    }

    /**
     * Whether a generated binding may map {@code type} by its members: a record, or a concrete class of the
     * application. The platform's types are leaves or containers; an interface or an abstract class is written by the
     * class of its value, through the runtime.
     */
    private static boolean holdsMembers(Class<?> type) {
        if (type.isRecord()) return true;
        String pkg = type.getPackageName();
        return !type.isInterface() && !type.isPrimitive() && !type.isEnum() && !Modifier.isAbstract(type.getModifiers())
                && !pkg.startsWith("java.") && !pkg.startsWith("javax.") && !pkg.startsWith("jakarta.");
    }

    /** Queues the types of the components of a record, or of the fields and getters of a bean and its superclasses. */
    private static void addMembers(Class<?> type, java.util.Deque<Type> todo) {
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) todo.add(component.getGenericType());
        } else if (holdsMembers(type)) {
            addBeanMembers(type, todo);
        }
    }

    /**
     * Queues the types of the public getters of a bean, then of the instance fields of the bean and its superclasses.
     * {@code type} is a concrete class, never {@code null}: its superclasses end at {@code Object}.
     */
    private static void addBeanMembers(Class<?> type, java.util.Deque<Type> todo) {
        for (Method method : type.getMethods()) {
            if (isGetter(method)) todo.add(method.getGenericReturnType());
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) todo.add(field.getGenericType());
            }
        }
    }

    private static boolean isGetter(Method method) {
        String name = method.getName();
        return method.getParameterCount() == 0 && method.getReturnType() != void.class
                && !Modifier.isStatic(method.getModifiers()) && method.getDeclaringClass() != Object.class
                && (name.startsWith("get") || name.startsWith("is"));
    }

    private static boolean writesWithCodec(Class<?> type) {
        return declaresCustomisation(type, jakarta.json.bind.annotation.JsonbTypeSerializer.class);
    }

    private static Bearer findCodecBearer(Class<?> type) {
        if (writesWithCodec(type)) return new Bearer(type, null);
        if (type.isInterface() || type.isPrimitive() || type.isArray() || Modifier.isAbstract(type.getModifiers())) {
            return Bearer.NONE;
        }
        for (Class<?> c = type.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (writesWithCodec(c)) return new Bearer(c, null);
        }
        List<Class<?>> closest = closestInterfaceCodecs(type);
        if (closest.isEmpty()) return Bearer.NONE;
        if (closest.size() == 1) return new Bearer(closest.getFirst(), null);
        return new Bearer(null, type.getName() + " inherits a type-level adapter or serializer from each of the"
                + " interfaces " + closest.stream().map(Class::getName).sorted().toList()
                + ", none of which extends another: declare the one that writes it on the class, or on an interface"
                + " that extends them");
    }

    /**
     * The interfaces of {@code type} and of its superclasses, at any depth, that declare an adapter or a serializer,
     * less those another of them extends: a closer interface hides what a farther one would write.
     */
    private static List<Class<?>> closestInterfaceCodecs(Class<?> type) {
        var pending = new java.util.ArrayDeque<Class<?>>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) pending.addAll(List.of(c.getInterfaces()));
        var seen = new java.util.HashSet<Class<?>>();
        var carriers = new ArrayList<Class<?>>();
        while (!pending.isEmpty()) {
            Class<?> next = pending.poll();
            if (seen.add(next)) {
                if (writesWithCodec(next)) carriers.add(next);
                pending.addAll(List.of(next.getInterfaces()));
            }
        }
        return carriers.stream()
                .filter(c -> carriers.stream().noneMatch(other -> !other.equals(c) && c.isAssignableFrom(other)))
                .toList();
    }

    /**
     * The writer of a type by the codec {@code bearer} declares. A serializer is given a context of its own call,
     * which writes the very instance the serializer hands back to it by the writer of the class of that instance: the
     * common serializer that wraps a value, or that writes a subclass of its type through {@code ctx.serialize}, called
     * itself until the stack overflowed (BUG-20261210-103, BUG-20261210-104). The context is a marker the call
     * carries, so the guard costs no stack frame per level. {@code mapping} writes a value of that type without the
     * codec.
     */
    private BindingWriter guardedCodec(Class<?> bearer, java.util.function.Supplier<BindingWriter> mapping) {
        var serializer = bearer.getAnnotation(jakarta.json.bind.annotation.JsonbTypeSerializer.class);
        if (serializer == null || bearer.isAnnotationPresent(jakarta.json.bind.annotation.JsonbTypeAdapter.class)) {
            return declaredWriter(bearer);
        }
        return new SerializerCodec(bearer, serializer.value(), lazily(mapping));
    }

    /** Whether a class is below a {@code @JsonbTypeInfo}: its values are written with their discriminators. */
    private static final ClassValue<Boolean> BELOW_TYPE_INFO = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return findTypeInfo(type) != null;
        }
    };

    /** The type-level serializer {@code bearer} declares, for one type it writes. */
    private final class SerializerCodec implements BindingWriter {
        private final Class<?> bearer;
        @SuppressWarnings("rawtypes")
        private final Class<? extends jakarta.json.bind.serializer.JsonbSerializer> serializerClass;
        @SuppressWarnings("rawtypes")
        private final java.util.function.Supplier<? extends jakarta.json.bind.serializer.JsonbSerializer> serializer;
        /** The mapping of the type without the serializer. */
        private final BindingWriter own;
        /** What the context of a call writes the instance handed back by. */
        private final BindingWriter handBack = this::writeHandedBack;

        @SuppressWarnings("rawtypes")
        SerializerCodec(Class<?> bearer, Class<? extends jakarta.json.bind.serializer.JsonbSerializer> serializerClass,
                        BindingWriter own) {
            this.bearer = bearer;
            this.serializerClass = serializerClass;
            this.serializer = serializerOf(serializerClass);
            this.own = own;
        }

        /**
         * Runs the serializer with a context of its own call. The instance handed back as it is goes to
         * {@link #writeHandedBack}; met again inside another value, it is refused (BUG-20261210-165).
         */
        @Override
        @SuppressWarnings("unchecked")
        public void write(JsonGenerator g, Object value) {
            if (value == null) {
                g.writeNull();
                return;
            }
            Object call = CodecCalls.enter(this, serializerClass, value);
            try {
                serializer.get().serialize(value, g, new CodecSerializationContext(serContext, value, handBack));
            } finally {
                CodecCalls.exit(call);
            }
        }

        /**
         * Writes {@code value}, which this serializer handed back, by the writer of its class: its mapping when that
         * writer is this same serializer, else the closer codec its class declares or inherits, which hides what it
         * hides, then the mapping of the class (BUG-20261210-104). A subclass written as a concrete class keeps its
         * own members. The writer is chosen by the class of the value, not by the type the serializer writes: a class
         * below a {@code @JsonbTypeInfo} takes the writer of a subtype, which applies the codecs the configuration
         * registers for it, and, when it is this same serializer, writes the discriminators and the members without
         * running the serializer a second time.
         */
        private void writeHandedBack(JsonGenerator g, Object value) {
            Class<?> type = value.getClass();
            BindingWriter writer = Boolean.TRUE.equals(BELOW_TYPE_INFO.get(type)) ? subtypeWriters.get(type) : writerFor(type);
            if (writer instanceof SerializerCodec codec && codec.bearer.equals(bearer)) {
                codec.own.write(g, value);
            } else {
                writer.write(g, value);
            }
        }
    }

    /** {@code mapping}'s writer, resolved at its first write: the mapping of a class may hold the class itself. */
    private static BindingWriter lazily(java.util.function.Supplier<BindingWriter> mapping) {
        var resolved = new java.util.concurrent.atomic.AtomicReference<BindingWriter>();
        return (g, value) -> {
            BindingWriter writer = resolved.get();
            if (writer == null) {
                writer = mapping.get();
                resolved.set(writer);
            }
            writer.write(g, value);
        };
    }

    /** Writer that resolves at runtime via {@code value.getClass()}: needed for
     *  untyped collections/maps (raw types) or when the static type is {@code Object}. */
    private BindingWriter dynamicWriter() {
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            OwnedClassCache<BindingWriter> writers =
                    globalAdapters.isEmpty() && globalSerializers.isEmpty() ? cache : classWriters;
            writers.get(value.getClass()).write(g, value);
        };
    }

    /**
     * The writer of each class a value is written by, when the configuration registers adapters or serializers: the
     * one it registers for the class, which a value written as {@code Object} or as an interface passed by
     * (BUG-20261210-117), else the writer of the class.
     */
    private final OwnedClassCache<BindingWriter> classWriters = new OwnedClassCache<>(this::classWriter);

    private BindingWriter classWriter(Class<?> type) {
        var configured = configuredWriterFor(type);
        return configured != null ? configured : cache.get(type);
    }

    private static Class<?> rawOf(Type t) {
        if (t instanceof Class<?> c) return c;
        if (t instanceof java.lang.reflect.ParameterizedType p) return (Class<?>) p.getRawType();
        return Object.class;
    }

    /**
     * Resolution for parameterized types: Collection&lt;E&gt;, Map&lt;String,V&gt;,
     * Optional&lt;E&gt;. The resulting writer is <em>type-specific</em> and not cached
     * by class — the JVM still reuses the same instance for identical types via
     * internal memoization (M5: dedicated cache if needed).
     */
    private BindingWriter parameterizedWriter(java.lang.reflect.ParameterizedType p) {
        Class<?> raw = (Class<?>) p.getRawType();
        Type[] args = p.getActualTypeArguments();
        if (java.util.Map.class.isAssignableFrom(raw)) {
            BindingWriter valueWriter = args.length >= 2 ? writerFor(args[1]) : dynamicWriter();
            return mapWriter(valueWriter);
        }
        if (java.util.Collection.class.isAssignableFrom(raw)) {
            BindingWriter elemWriter = args.length >= 1 ? writerFor(args[0]) : dynamicWriter();
            return collectionWriter(elemWriter);
        }
        if (raw == java.util.Optional.class) {
            BindingWriter inner = args.length >= 1 ? writerFor(args[0]) : dynamicWriter();
            return optionalWriter(inner);
        }
        return cache.get(raw);
    }

    private static final BindingWriter INT_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (int x : (int[]) v) g.write(x);
        g.writeEnd();
    };
    private static final BindingWriter LONG_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (long x : (long[]) v) g.write(x);
        g.writeEnd();
    };
    private static final BindingWriter DOUBLE_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (double x : (double[]) v) g.write(x);
        g.writeEnd();
    };
    private static final BindingWriter FLOAT_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (float x : (float[]) v) g.write(floatNumber(x));
        g.writeEnd();
    };
    private static final BindingWriter SHORT_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (short x : (short[]) v) g.write(x);
        g.writeEnd();
    };
    private static final BindingWriter CHAR_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (char x : (char[]) v) g.write(String.valueOf(x));
        g.writeEnd();
    };
    private static final BindingWriter BOOLEAN_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (boolean x : (boolean[]) v) g.write(x);
        g.writeEnd();
    };

    /** What a {@code NaN} or an infinite number is refused with, as the JSON-P generator says it. */
    private static final String NAN_OR_INFINITY = "JSON does not allow NaN or Infinity";

    /** The writers of the arrays of primitives but {@code byte}, by component type. */
    private static final java.util.Map<Class<?>, BindingWriter> PRIMITIVE_ARRAYS = java.util.Map.of(
            int.class, INT_ARRAY, long.class, LONG_ARRAY, double.class, DOUBLE_ARRAY, float.class, FLOAT_ARRAY,
            short.class, SHORT_ARRAY, char.class, CHAR_ARRAY, boolean.class, BOOLEAN_ARRAY);

    /**
     * The decimal value {@code Float.toString} gives for {@code f}, written as a {@code BigDecimal}: {@code 0.1f}
     * gives {@code 0.1}, not the {@code double} it widens to ({@code 0.10000000149011612}); {@code 1e10f} gives
     * {@code 1.0E+10}, {@code 1e-5f} {@code 0.000010}, {@code 16777216f} {@code 16777216} and {@code -0.0f}
     * {@code 0.0}. A {@code NaN} or an infinity is refused as the generator refuses a {@code double} one
     * (BUG-20261216-04).
     */
    static BigDecimal floatNumber(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) throw new NumberFormatException(NAN_OR_INFINITY);
        return new BigDecimal(Float.toString(f));
    }

    private BindingWriter arrayWriter(Class<?> componentType) {
        if (componentType == byte.class) return byteArrayWriter();
        BindingWriter primitives = PRIMITIVE_ARRAYS.get(componentType);
        if (primitives != null) return primitives;
        BindingWriter elem = writerFor(componentType);
        return (g, v) -> {
            g.writeStartArray();
            for (Object x : (Object[]) v) {
                if (x == null) g.writeNull();
                else elem.write(g, x);
            }
            g.writeEnd();
        };
    }

    /**
     * The writer of an array of primitives under the default binary data strategy ({@code BYTE}), or {@code null}
     * when {@code arrayType} is no such array: for {@link io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf}.
     */
    static BindingWriter primitiveArrayWriter(Class<?> arrayType) {
        Class<?> c = arrayType.getComponentType();
        if (c == null || !c.isPrimitive()) return null;
        return c == byte.class ? BYTE_ARRAY : PRIMITIVE_ARRAYS.get(c);
    }

    private static final BindingWriter BYTE_ARRAY = (g, v) -> {
        g.writeStartArray();
        for (byte b : (byte[]) v) g.write(b);
        g.writeEnd();
    };

    /**
     * JSON-B 3.0 §3.3.1 — byte[]:
     * <ul>
     *   <li>BYTE (default): array of signed integers [-128..127]</li>
     *   <li>BASE_64: standard base64 string with padding</li>
     *   <li>BASE_64_URL: URL-safe base64 string without padding</li>
     * </ul>
     */
    private BindingWriter byteArrayWriter() {
        String s = binaryDataStrategy;
        if ("BASE_64".equals(s)) {
            return (g, v) -> g.write(java.util.Base64.getEncoder().encodeToString((byte[]) v));
        }
        if ("BASE_64_URL".equals(s)) {
            return (g, v) -> g.write(java.util.Base64.getUrlEncoder().encodeToString((byte[]) v));
        }
        // BYTE by default
        return BYTE_ARRAY;
    }

    private BindingWriter collectionWriter(BindingWriter elem) {
        return (g, v) -> {
            g.writeStartArray();
            for (Object x : (Iterable<?>) v) {
                if (x == null) g.writeNull();
                else elem.write(g, x);
            }
            g.writeEnd();
        };
    }

    private BindingWriter mapWriter(BindingWriter valueWriter) {
        return (g, v) -> {
            g.writeStartObject();
            for (var entry : ((java.util.Map<?, ?>) v).entrySet()) {
                Object key = entry.getKey();
                if (!(key instanceof String s)) {
                    throw new JsonbException("Map keys must be String for JSON-B (got " + (key == null ? "null" : key.getClass()) + ")");
                }
                Object val = entry.getValue();
                g.writeKey(s);
                if (val == null) g.writeNull();
                else valueWriter.write(g, val);
            }
            g.writeEnd();
        };
    }

    private BindingWriter optionalWriter(BindingWriter inner) {
        return (g, v) -> {
            var opt = (java.util.Optional<?>) v;
            if (opt.isEmpty()) g.writeNull();
            else inner.write(g, opt.get());
        };
    }

    // ===== Resolution =====

    private static Class<?> boxOf(Class<?> p) {
        if (p == int.class) return Integer.class;
        if (p == long.class) return Long.class;
        if (p == double.class) return Double.class;
        if (p == float.class) return Float.class;
        if (p == short.class) return Short.class;
        if (p == byte.class) return Byte.class;
        if (p == char.class) return Character.class;
        if (p == boolean.class) return Boolean.class;
        return Object.class;
    }

    private BindingWriter resolveRecord(Class<?> type) {
        RecordComponent[] comps = type.getRecordComponents();
        var props = new ArrayList<Property>(comps.length);
        for (RecordComponent c : comps) {
            if (isJsonbTransient(c)) continue;
            Method accessor = c.getAccessor();
            String name = jsonbName(c, c.getName());
            boolean nillable = componentNillable(type, c);
            BindingWriter w = componentWriter(type, c);
            // P6.1 — prefer LambdaMetafactory; fallback to reflection setAccessible.
            Accessor acc = tryLambdaAccessor(type, accessor.getName(), c.getType());
            if (acc == null) {
                accessor.trySetAccessible();
                acc = new MethodAccessor(accessor);
            }
            props.add(new Property(name, acc, w, nillable));
        }
        applyRecordPropertyOrder(type, props);
        return (g, value) -> writeObject(g, value, props);
    }

    /**
     * {@code @JsonbPropertyOrder} on a record: the components it names first, in its order, the others in their
     * declaration order (BUG-20261101-11). A name is matched against the JSON names first, as on a class, then
     * against the Java names, which the JSON-B API says the annotation lists: a component renamed by
     * {@code @JsonbProperty} was matched by its JSON name only (BUG-20261216-04).
     */
    private void applyRecordPropertyOrder(Class<?> type, List<Property> props) {
        var order = type.getAnnotation(jakarta.json.bind.annotation.JsonbPropertyOrder.class);
        if (order == null) return;
        java.util.Map<String, String> javaNames = new java.util.HashMap<>();
        for (RecordComponent c : type.getRecordComponents()) {
            if (!isJsonbTransient(c)) javaNames.put(jsonbName(c, c.getName()), c.getName());
        }
        var remaining = new ArrayList<>(props);
        var ordered = new ArrayList<Property>(props.size());
        for (String n : order.value()) {
            Property p = firstNamed(remaining, q -> q.name.equals(n));
            if (p == null) p = firstNamed(remaining, q -> n.equals(javaNames.get(q.name)));
            if (p != null) {
                remaining.remove(p);
                ordered.add(p);
            }
        }
        props.clear();
        props.addAll(ordered);
        props.addAll(remaining);
    }

    /** The first of {@code props} that {@code named} accepts, or {@code null}. */
    private static Property firstNamed(List<Property> props, java.util.function.Predicate<Property> named) {
        for (Property p : props) {
            if (named.test(p)) return p;
        }
        return null;
    }

    /**
    /**
     * If the component has {@code @JsonbTypeAdapter(class)}, returns a writer that:
     * 1. instantiates the adapter via its no-arg ctor,
     * 2. invokes {@code adaptToJson(value)} on the value,
     * 3. delegates writing the result to the writer for the {@code Adapted} type
     *    (derived from the parameterized super interface
     *    {@code JsonbAdapter<Original, Adapted>}).
     */
    private java.util.Optional<BindingWriter> customAdapterWriter(RecordComponent c) {
        return adapterWriterFromAnnotation(componentAnnotation(c, jakarta.json.bind.annotation.JsonbTypeAdapter.class));
    }

    /**
     * Searches for {@code @JsonbTypeAdapter} on {@code member} (field or method)
     * or, as a fallback, on the {@code underlying} field. Returns the adapted
     * writer or empty.
     */
    java.util.Optional<BindingWriter> customAdapterWriter(java.lang.reflect.AnnotatedElement member,
                                                          java.lang.reflect.Field underlying) {
        var ann = member == null ? null : member.getAnnotation(jakarta.json.bind.annotation.JsonbTypeAdapter.class);
        if (ann == null && underlying != null) {
            ann = underlying.getAnnotation(jakarta.json.bind.annotation.JsonbTypeAdapter.class);
        }
        return adapterWriterFromAnnotation(ann);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private java.util.Optional<BindingWriter> adapterWriterFromAnnotation(jakarta.json.bind.annotation.JsonbTypeAdapter ann) {
        if (ann == null) return java.util.Optional.empty();
        Class<? extends jakarta.json.bind.adapter.JsonbAdapter> adapterClass = ann.value();
        java.util.function.Supplier<? extends jakarta.json.bind.adapter.JsonbAdapter> adapter;
        try {
            // §5 — CDI resolution if a container is available, otherwise newInstance.
            adapter = CdiResolver.supplier(adapterClass, cdiHandles);
        } catch (ReflectiveOperationException e) {
            throw new JsonbException("Cannot instantiate JsonbAdapter " + adapterClass, e);
        }
        java.lang.reflect.Type adaptedGeneric = findAdaptedGenericType(adapterClass);
        BindingWriter inner = writerForGeneric(adaptedGeneric);
        return java.util.Optional.of((g, value) -> {
            Object call = value == null ? null : CodecCalls.enter(adapter, adapterClass, value);
            try {
                writeAdapted(g, adapter.get(), value, inner);
            } finally {
                CodecCalls.exit(call);
            }
        });
    }

    /** Variant of {@link #writerFor(Type)} without the adapter short-circuit. Preserves ParameterizedType. */
    private BindingWriter writerForGeneric(java.lang.reflect.Type t) {
        if (t == null) return dynamicWriter();
        if (t instanceof java.lang.reflect.ParameterizedType p) return parameterizedWriter(p);
        if (t instanceof java.lang.reflect.GenericArrayType ga) return arrayWriter(rawOf(ga.getGenericComponentType()));
        Class<?> raw = rawOf(t);
        return writerForRaw(raw);
    }

    /** Examines the generics of the {@code JsonbAdapter<Original, Adapted>} interface. */
    @SuppressWarnings("rawtypes")
    static Class<?> findAdaptedType(Class<? extends jakarta.json.bind.adapter.JsonbAdapter> adapterClass) {
        java.lang.reflect.Type t = findAdaptedGenericType(adapterClass);
        if (t instanceof Class<?> c) return c;
        if (t instanceof java.lang.reflect.ParameterizedType ap) return (Class<?>) ap.getRawType();
        return Object.class;
    }

    /** Returns the full {@link java.lang.reflect.Type} (including generics) of the Adapted parameter. */
    @SuppressWarnings("rawtypes")
    static java.lang.reflect.Type findAdaptedGenericType(Class<? extends jakarta.json.bind.adapter.JsonbAdapter> adapterClass) {
        for (Class<?> c = adapterClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Type t : c.getGenericInterfaces()) {
                if (t instanceof java.lang.reflect.ParameterizedType pt
                        && pt.getRawType() == jakarta.json.bind.adapter.JsonbAdapter.class) {
                    return pt.getActualTypeArguments()[1];
                }
            }
        }
        return Object.class;
    }

    /**
     * Date writer for a given member (field or method), searching @JsonbDateFormat at
     * multiple levels: member > declaring type > package > JsonbConfig.DATE_FORMAT.
     * Returns empty if {@code rawType} is not a supported date type or if no pattern exists.
     */
    private java.util.Optional<BindingWriter> dateWriter(Class<?> rawType, java.lang.reflect.AnnotatedElement member, Class<?> declaringType) {
        if (!isDateLikeType(rawType)) return java.util.Optional.empty();
        DateFormatSpec spec = findDateFormatSpec(member, declaringType, configLocale);
        if (spec == null) return java.util.Optional.empty();
        return java.util.Optional.of(makeDateWriter(rawType, spec));
    }

    private java.util.Optional<BindingWriter> globalDateWriter(Class<?> rawType) {
        if (!isDateLikeType(rawType)) return java.util.Optional.empty();
        if (defaultDateFormat == null) return java.util.Optional.empty();
        java.util.Locale loc = configLocale != null ? configLocale : java.util.Locale.getDefault();
        return java.util.Optional.of(makeDateWriter(rawType, new DateFormatSpec(defaultDateFormat, loc)));
    }

    /**
     * Custom numeric writer via @JsonbNumberFormat (member > type > package > config).
     * Returns empty if not applicable.
     */
    private java.util.Optional<BindingWriter> numberWriter(Class<?> rawType, java.lang.reflect.AnnotatedElement member, Class<?> declaringType) {
        if (!isNumericType(rawType)) return java.util.Optional.empty();
        var spec = findNumberFormatSpec(member, declaringType);
        if (spec == null) return java.util.Optional.empty();
        return java.util.Optional.of(numberWriter(spec));
    }

    private static BindingWriter numberWriter(NumberFormatSpec spec) {
        java.text.NumberFormat fmt;
        if (DEFAULT_FORMAT.equals(spec.pattern()) || spec.pattern().isEmpty()) {
            var sym = java.text.DecimalFormatSymbols.getInstance(spec.locale());
            normalizeFrenchGroupSeparator(sym);
            fmt = new java.text.DecimalFormat(((java.text.DecimalFormat) java.text.NumberFormat.getInstance(spec.locale())).toPattern(), sym);
        } else {
            var sym = new java.text.DecimalFormatSymbols(spec.locale());
            normalizeFrenchGroupSeparator(sym);
            fmt = new java.text.DecimalFormat(spec.pattern(), sym);
        }
        return (g, value) -> {
            if (value == null) {
                g.writeNull();
                return;
            }
            if (value instanceof BigDecimal decimal) checkExpansion(decimal);
            // A NumberFormat is not thread-safe: each write formats with its own copy.
            g.write(((java.text.NumberFormat) fmt.clone()).format(value));
        };
    }

    /**
     * A format writes every digit of a number, so one read from a document as {@code 1e1000000000} and written back
     * would take a billion characters (BUG-20261203-18).
     */
    private static void checkExpansion(BigDecimal value) {
        try {
            io.vidocq.jakartaee.champollion.jsonp.internal.NumberLimits.checkScale(value);
        } catch (ArithmeticException e) {
            throw new JsonbException("Cannot format number: " + e.getMessage(), e);
        }
    }

    /**
     * The writer of a date-like type under {@code @JsonbDateFormat(value = pattern, locale = locale)}, as a property
     * carrying it is written: for {@link io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf}.
     */
    static BindingWriter formattedDateWriter(Class<?> type, String pattern, String locale) {
        return makeDateWriter(type, new DateFormatSpec(pattern, formatLocale(locale, null)));
    }

    /** The writer of a number under {@code @JsonbNumberFormat(value = pattern, locale = locale)}. */
    static BindingWriter formattedNumberWriter(String pattern, String locale) {
        return numberWriter(new NumberFormatSpec(pattern, formatLocale(locale, null)));
    }

    /**
     * TCK compatibility for §JsonbNumberFormat: since Java 13 / modern CLDR, the
     * French grouping separator is U+202F (NNBSP, NARROW NO-BREAK SPACE); the
     * JSON-B 3.0 TCK expects U+00A0 (NBSP). Reimpose NBSP to stay compliant.
     */
    private static void normalizeFrenchGroupSeparator(java.text.DecimalFormatSymbols sym) {
        char sep = sym.getGroupingSeparator();
        if (sep == '\u202F' || sep == ' ') {
            sym.setGroupingSeparator('\u00A0');
        }
    }

    static boolean isNumericType(Class<?> rawType) {
        if (rawType.isPrimitive()) {
            return rawType == int.class || rawType == long.class || rawType == double.class
                    || rawType == float.class || rawType == short.class || rawType == byte.class;
        }
        return Number.class.isAssignableFrom(rawType);
    }

    record NumberFormatSpec(String pattern, java.util.Locale locale) {}

    private NumberFormatSpec findNumberFormatSpec(java.lang.reflect.AnnotatedElement member, Class<?> declaringType) {
        var ann = formatAnnotation(member, declaringType, jakarta.json.bind.annotation.JsonbNumberFormat.class);
        return ann == null ? null : new NumberFormatSpec(ann.value(), formatLocale(ann.locale(), configLocale));
    }

    /**
     * The format annotation that applies to a member: on the member itself, else on its declaring type or a
     * superclass, else on the package of one of them.
     */
    private static <A extends java.lang.annotation.Annotation> A formatAnnotation(
            java.lang.reflect.AnnotatedElement member, Class<?> declaringType, Class<A> annotationType) {
        A ann = member == null ? null : member.getAnnotation(annotationType);
        if (ann == null) ann = typeAnnotation(declaringType, annotationType);
        if (ann == null) ann = packageAnnotation(declaringType, annotationType);
        return ann;
    }

    /** The annotation on {@code type} or its closest superclass carrying it, or {@code null}. */
    private static <A extends java.lang.annotation.Annotation> A typeAnnotation(Class<?> type, Class<A> annotationType) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            A ann = c.getAnnotation(annotationType);
            if (ann != null) return ann;
        }
        return null;
    }

    /**
     * The annotation on the package of {@code type} or of its closest superclass carrying it, or {@code null}.
     * Superclass packages count because anonymous inner classes inherit from their parent.
     */
    private static <A extends java.lang.annotation.Annotation> A packageAnnotation(Class<?> type, Class<A> annotationType) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            var pkg = c.getPackage();
            A ann = pkg == null ? null : pkg.getAnnotation(annotationType);
            if (ann != null) return ann;
        }
        return null;
    }

    static boolean isDateLikeType(Class<?> rawType) {
        return rawType == java.time.LocalDate.class
                || rawType == java.time.LocalDateTime.class
                || rawType == java.time.OffsetDateTime.class
                || rawType == java.time.ZonedDateTime.class
                || rawType == java.time.Instant.class
                || rawType == java.time.LocalTime.class
                || rawType == java.time.OffsetTime.class
                || rawType == java.time.Duration.class
                || rawType == java.time.Period.class
                || java.util.Date.class.isAssignableFrom(rawType)
                || java.util.Calendar.class.isAssignableFrom(rawType);
    }

    record DateFormatSpec(String pattern, java.util.Locale locale) {
        boolean isDefault() { return DEFAULT_FORMAT.equals(pattern); }
    }

    static DateFormatSpec findDateFormatSpec(java.lang.reflect.AnnotatedElement member, Class<?> declaringType,
                                             java.util.Locale configLocale) {
        var ann = formatAnnotation(member, declaringType, jakarta.json.bind.annotation.JsonbDateFormat.class);
        return ann == null ? null : new DateFormatSpec(ann.value(), formatLocale(ann.locale(), configLocale));
    }

    /**
     * The locale of a {@code @JsonbNumberFormat} or {@code @JsonbDateFormat} whose {@code locale} is {@code tag}: the
     * one it names, else {@code configLocale}, the locale of the configuration (JSON-B 3.0 §4.8), else
     * {@link java.util.Locale#ROOT}, which does not depend on the machine.
     */
    static java.util.Locale formatLocale(String tag, java.util.Locale configLocale) {
        if (tag != null && !tag.isEmpty() && !DEFAULT_FORMAT.equals(tag)) return java.util.Locale.forLanguageTag(tag);
        return configLocale != null ? configLocale : java.util.Locale.ROOT;
    }

    /**
     * Detects whether a pattern uses characters specific to {@link java.time.format.DateTimeFormatter}
     * that are not supported by {@link java.text.SimpleDateFormat} (notably {@code x}, {@code X}, {@code Z}
     * with certain counts). Date/Calendar are then routed through DateTimeFormatter after conversion
     * to {@code ZonedDateTime}.
     */
    private static boolean patternUsesDateTimeFormatterChars(String pattern) {
        if (pattern == null) return false;
        boolean inLiteral = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\'') {
                inLiteral = !inLiteral;
            } else if (!inLiteral && (c == 'x' || c == 'O' || c == 'V')) {
                return true;
            }
        }
        return false;
    }

    private static BindingWriter makeDateWriter(Class<?> rawType, DateFormatSpec spec) {
        if (java.util.Date.class.isAssignableFrom(rawType)) return utilDateWriter(spec);
        if (java.util.Calendar.class.isAssignableFrom(rawType)) return calendarWriter(spec);
        // Duration / Period: fixed ISO 8601 format — DateTimeFormatter patterns do not apply.
        if (rawType == java.time.Duration.class || rawType == java.time.Period.class) {
            return (g, value) -> {
                if (value == null) { g.writeNull(); return; }
                g.write(value.toString());
            };
        }
        return temporalWriter(spec);
    }

    private static BindingWriter utilDateWriter(DateFormatSpec spec) {
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            if (spec.isDefault()) {
                g.write(((java.util.Date) value).toInstant().atZone(java.time.ZoneId.of("UTC"))
                        .format(java.time.format.DateTimeFormatter.ISO_ZONED_DATE_TIME));
            } else if (patternUsesDateTimeFormatterChars(spec.pattern())) {
                var zdt = ((java.util.Date) value).toInstant().atZone(java.time.ZoneOffset.UTC);
                var fmt = java.time.format.DateTimeFormatter.ofPattern(spec.pattern(), spec.locale());
                g.write(fmt.format(zdt));
            } else {
                var sdf = new java.text.SimpleDateFormat(spec.pattern(), spec.locale());
                sdf.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                g.write(sdf.format((java.util.Date) value));
            }
        };
    }

    private static BindingWriter calendarWriter(DateFormatSpec spec) {
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            var cal = (java.util.Calendar) value;
            var zdt = cal.toInstant().atZone(cal.getTimeZone().toZoneId());
            if (spec.isDefault()) {
                g.write(zdt.format(java.time.format.DateTimeFormatter.ISO_ZONED_DATE_TIME));
            } else {
                // Convert via ZonedDateTime to align with the ZonedDateTime UTC format
                // (strict IJSON §3.5.1 requires Date/Calendar to produce the same
                // format as a ZonedDateTime).
                var fmt = java.time.format.DateTimeFormatter.ofPattern(spec.pattern(), spec.locale());
                g.write(fmt.format(zdt));
            }
        };
    }

    /**
     * java.time: convert to ZonedDateTime UTC when needed to absorb patterns
     * that require absolute fields (yyyy/MM/dd HH:mm:ss).
     */
    private static BindingWriter temporalWriter(DateFormatSpec spec) {
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            if (spec.isDefault()) {
                g.write(value.toString());
                return;
            }
            var fmt = java.time.format.DateTimeFormatter.ofPattern(spec.pattern(), spec.locale());
            g.write(fmt.format(formattableTemporal(value)));
        };
    }

    private static java.time.temporal.TemporalAccessor formattableTemporal(Object value) {
        return switch (value) {
            case java.time.LocalDate ld -> ld.atStartOfDay(java.time.ZoneOffset.UTC);
            case java.time.LocalDateTime ldt -> ldt.atZone(java.time.ZoneOffset.UTC);
            case java.time.LocalTime lt -> lt.atDate(java.time.LocalDate.of(1970, 1, 1)).atZone(java.time.ZoneOffset.UTC);
            case java.time.Instant inst -> inst.atZone(java.time.ZoneOffset.UTC);
            case java.time.temporal.TemporalAccessor ta -> ta;
            default -> throw new JsonbException("Cannot format type with date pattern: " + value.getClass());
        };
    }

    /**
     * The writer of a record component, a property like any other: {@code @JsonbTypeAdapter}, else
     * {@code @JsonbTypeSerializer} (BUG-20261212-37), else {@code @JsonbDateFormat} or {@code @JsonbNumberFormat}
     * on the accessor or the field (where a component's annotation lands), the record type or its package, else the
     * config's date format, else the type's writer.
     */
    private BindingWriter componentWriter(Class<?> type, RecordComponent c) {
        Method accessor = c.getAccessor();
        Field field = findFieldByName(type, c.getName());
        var memberForDate = annotatedMember(accessor, field, jakarta.json.bind.annotation.JsonbDateFormat.class);
        var memberForNumber = annotatedMember(accessor, field, jakarta.json.bind.annotation.JsonbNumberFormat.class);
        return customAdapterWriter(c)
                .or(() -> customSerializerWriter(accessor, field))
                .or(() -> dateWriter(c.getType(), memberForDate, type))
                .or(() -> globalDateWriter(c.getType()))
                .or(() -> numberWriter(c.getType(), memberForNumber, type))
                .orElseGet(() -> memberWriter(c.getGenericType()));
    }

    /** Whether a null component is written: its accessor or field, else the record type, its package, the config. */
    private boolean componentNillable(Class<?> type, RecordComponent c) {
        return computeNillable(c.getAccessor(), findFieldByName(type, c.getName()), type);
    }

    private BindingWriter resolvePojo(Class<?> type) {
        List<Property> props = pojoProperties(type);
        if (props.isEmpty()) {
            // JSON-B 3.0 §3.7: object with no visible property → empty JSON object {}.
            return (g, value) -> {
                if (value == null) g.writeNull();
                else { g.writeStartObject(); g.writeEnd(); }
            };
        }
        return (g, value) -> writeObject(g, value, props);
    }

    /**
     * The properties a bean writes, in their order: those of its getters and public fields, less what it hides
     * ({@code @JsonbTransient}, transient or static fields, non-public accessors, the visibility strategy), each with
     * its name, its nillability and its customisations. A class below a {@code @JsonbTypeInfo} writes the same ones
     * after its discriminators (BUG-20261210-22).
     */
    private List<Property> pojoProperties(Class<?> type) {
        validateTransientCombinations(type);
        // 1) Getters of the hierarchy; 2) public fields not covered by a getter and not hidden.
        var hiddenProps = new java.util.HashSet<String>();
        var getterByProp = discoverGetters(type, hiddenProps);
        var props = new ArrayList<Property>();
        for (var e : getterByProp.entrySet()) {
            props.add(getterProperty(type, e.getKey(), e.getValue()));
        }
        for (Field f : type.getFields()) {
            if (isFieldCandidate(f, getterByProp.keySet(), hiddenProps)) props.add(fieldProperty(type, f));
        }

        applyVisibilityStrategy(type, getterByProp.keySet(), hiddenProps, props);
        rejectDuplicateNames(type, props);

        // Tri selon @JsonbPropertyOrder + JsonbConfig.PROPERTY_ORDER_STRATEGY.
        applyPropertyOrder(type, props);
        return props;
    }

    /**
     * Discovers the getters of the hierarchy (including private/protected/package ones), by property name.
     * JSON-B 3.0 §3.7.1: only public getters are considered by default, but the EXISTENCE of a non-public
     * accessor hides the property (a public field is not enough); the names of the hidden properties are added
     * to {@code hiddenProps} and removed from the result.
     */
    private static java.util.SequencedMap<String, Method> discoverGetters(Class<?> type, java.util.Set<String> hiddenProps) {
        var getterByProp = new java.util.LinkedHashMap<String, Method>();
        for (Method m : accessorCandidates(type)) {
            String propName = getterPropertyName(m);
            if (propName == null) continue;
            if (hidesProperty(type, m, propName)) hiddenProps.add(propName);
            else preferGetter(getterByProp, propName, m);
        }
        hiddenProps.addAll(transientMisnamedAccessorProperties(type));
        // Removes hidden props in case both public/non-public are present
        getterByProp.keySet().removeAll(hiddenProps);
        return getterByProp;
    }

    /**
     * The methods that may be accessors of {@code type}: those declared along its superclasses, then the default
     * methods of its interfaces, each signature taken from its most specific declaration only. An override decides
     * the visibility of the method it overrides: a public override of a protected getter is a public getter.
     */
    static List<Method> accessorCandidates(Class<?> type) {
        List<Method> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<Class<?>> interfaces = new java.util.ArrayDeque<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            addMostSpecific(c.getDeclaredMethods(), seen, out, false);
            interfaces.addAll(java.util.Arrays.asList(c.getInterfaces()));
        }
        java.util.Set<Class<?>> visited = new java.util.HashSet<>();
        while (!interfaces.isEmpty()) {
            Class<?> itf = interfaces.poll();
            if (!visited.add(itf)) continue;
            addMostSpecific(itf.getDeclaredMethods(), seen, out, true);
            interfaces.addAll(java.util.Arrays.asList(itf.getInterfaces()));
        }
        return out;
    }

    private static void addMostSpecific(Method[] declared, java.util.Set<String> seen, List<Method> out,
                                        boolean defaultsOnly) {
        for (Method m : declared) {
            boolean candidate = !m.isBridge() && !m.isSynthetic() && !Modifier.isStatic(m.getModifiers())
                    && (!defaultsOnly || m.isDefault());
            if (candidate && seen.add(m.getName() + java.util.Arrays.toString(m.getParameterTypes()))) out.add(m);
        }
    }

    /** The bean property read by {@code m}, or {@code null} when {@code m} is not an instance getter. */
    static String getterPropertyName(Method m) {
        if (Modifier.isStatic(m.getModifiers()) || m.isBridge() || m.isSynthetic()
                || m.getParameterCount() != 0 || m.getReturnType() == void.class) {
            return null;
        }
        return beanPropertyOf(m);
    }

    /**
     * True when the getter hides its property: it is {@code @JsonbTransient}, or overrides or implements a method
     * that is, or it is not public (even if a public field exists), or (§3.7.1) its underlying field is static,
     * transient or {@code @JsonbTransient}.
     */
    private static boolean hidesProperty(Class<?> type, Method m, String propName) {
        if (isTransientAccessor(type, m) || !Modifier.isPublic(m.getModifiers())) {
            return true;
        }
        Field underlying = findFieldByName(type, propName);
        if (underlying == null) return false;
        int fMods = underlying.getModifiers();
        return Modifier.isStatic(fMods) || Modifier.isTransient(fMods)
                || underlying.isAnnotationPresent(jakarta.json.bind.annotation.JsonbTransient.class);
    }

    /** Keeps the preferred getter of a property: a {@code getXxx} over an {@code isXxx}, else the most specific type. */
    private static void preferGetter(java.util.Map<String, Method> getterByProp, String propName, Method m) {
        Method existing = getterByProp.putIfAbsent(propName, m);
        if (existing == null) return;
        boolean newIsGet = m.getName().startsWith("get");
        boolean existingIsGet = existing.getName().startsWith("get");
        boolean moreSpecific = existing.getReturnType().isAssignableFrom(m.getReturnType())
                && existing.getReturnType() != m.getReturnType();
        if ((newIsGet && !existingIsGet) || moreSpecific) getterByProp.put(propName, m);
    }

    private Property getterProperty(Class<?> type, String propName, Method m) {
        m.trySetAccessible();
        String name = jsonbNameFromMethod(m, propName);
        Field underlying = findFieldByName(type, propName);
        boolean nillable = computeNillable(m, underlying, type);
        // Date / Number format: @JsonbDateFormat / @JsonbNumberFormat on method, underlying field, type, package, or global config.
        var memberForDate = annotatedMember(m, underlying, jakarta.json.bind.annotation.JsonbDateFormat.class);
        var memberForNumber = annotatedMember(m, underlying, jakarta.json.bind.annotation.JsonbNumberFormat.class);
        // §4.7 — @JsonbTypeAdapter / @JsonbTypeSerializer on the getter or its underlying field.
        BindingWriter w = customAdapterWriter(m, underlying)
                .or(() -> customSerializerWriter(m, underlying))
                .or(() -> dateWriter(m.getReturnType(), memberForDate, type))
                .or(() -> globalDateWriter(m.getReturnType()))
                .or(() -> numberWriter(m.getReturnType(), memberForNumber, type))
                .orElseGet(() -> memberWriter(m.getGenericReturnType()));
        return new Property(name, getterAccessor(m), w, nillable);
    }

    /** The getter if it carries the annotation, else the underlying field if it does, else {@code null}. */
    private static java.lang.reflect.AnnotatedElement annotatedMember(
            Method getter, Field underlying, Class<? extends java.lang.annotation.Annotation> annotationType) {
        Method annotated = overriddenWith(getter, annotationType);
        if (annotated != null) return annotated;
        if (underlying != null && underlying.isAnnotationPresent(annotationType)) return underlying;
        return null;
    }

    /**
     * {@code m}, or the nearest method it overrides (superclasses first, then interfaces), that carries
     * {@code annotationType}: an override without the annotation keeps the customisation of the method it overrides.
     */
    static Method overriddenWith(Method m, Class<? extends java.lang.annotation.Annotation> annotationType) {
        return overriddenWith(m.getDeclaringClass(), m, annotationType);
    }

    /**
     * {@code m}, or the nearest method it overrides or implements as a member of {@code type} (superclasses first,
     * then interfaces, those of {@code type} included: a method inherited from a superclass implements the interface
     * methods {@code type} declares), that carries {@code annotationType}. A declaration counts when it has
     * {@code m}'s name, its number of parameters and parameter types {@code m}'s are assignable to (a generic
     * declaration erases to its bound), and is neither static, private, nor package-private in another package.
     */
    static Method overriddenWith(Class<?> type, Method m,
                                 Class<? extends java.lang.annotation.Annotation> annotationType) {
        if (m.isAnnotationPresent(annotationType)) return m;
        Class<?> start = m.getDeclaringClass().isAssignableFrom(type) ? type : m.getDeclaringClass();
        java.util.ArrayDeque<Class<?>> types = new java.util.ArrayDeque<>();
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c != m.getDeclaringClass()) types.add(c);
        }
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            types.addAll(java.util.Arrays.asList(c.getInterfaces()));
        }
        java.util.Set<Class<?>> visited = new java.util.HashSet<>();
        while (!types.isEmpty()) {
            Class<?> c = types.poll();
            Method candidate = visited.add(c) ? annotatedDeclaration(c, m, annotationType) : null;
            if (candidate != null) return candidate;
            if (c.isInterface()) types.addAll(java.util.Arrays.asList(c.getInterfaces()));
        }
        return null;
    }

    /**
     * Whether the accessor {@code m} of {@code type}, or a method it overrides or implements there, is
     * {@code @JsonbTransient}: an override that does not repeat the annotation keeps its property hidden, as it
     * keeps the other customisations.
     */
    static boolean isTransientAccessor(Class<?> type, Method m) {
        return overriddenWith(type, m, jakarta.json.bind.annotation.JsonbTransient.class) != null;
    }

    /** A method of {@code type} that {@code m} may override, when it carries {@code annotationType}. */
    private static Method annotatedDeclaration(Class<?> type, Method m,
                                               Class<? extends java.lang.annotation.Annotation> annotationType) {
        for (Method declared : type.getDeclaredMethods()) {
            if (declared.isAnnotationPresent(annotationType) && mayOverride(m, declared)) return declared;
        }
        return null;
    }

    /**
     * Whether {@code m} may override {@code declared}: same name and number of parameters, each parameter of
     * {@code m} assignable to {@code declared}'s (the erasure of a type variable is its bound, so {@code setId(Long)}
     * overrides {@code setId(ID)}), {@code declared} neither static nor private, and package-private only in
     * {@code m}'s package. An overload this lets through names the same bean property, which stays hidden.
     */
    private static boolean mayOverride(Method m, Method declared) {
        int mods = declared.getModifiers();
        if (!declared.getName().equals(m.getName()) || declared.getParameterCount() != m.getParameterCount()
                || Modifier.isStatic(mods) || Modifier.isPrivate(mods)) {
            return false;
        }
        boolean packagePrivate = !Modifier.isPublic(mods) && !Modifier.isProtected(mods);
        if (packagePrivate && !samePackage(declared.getDeclaringClass(), m.getDeclaringClass())) return false;
        Class<?>[] expected = declared.getParameterTypes();
        Class<?>[] actual = m.getParameterTypes();
        for (int i = 0; i < expected.length; i++) {
            if (!expected[i].isAssignableFrom(actual[i])) return false;
        }
        return true;
    }

    private static boolean samePackage(Class<?> a, Class<?> b) {
        // equals of a class loader is identity; Objects.equals also covers the null of the boot loader
        return Objects.equals(a.getClassLoader(), b.getClassLoader()) && a.getPackageName().equals(b.getPackageName());
    }

    /**
     * P6.1 — prefer LambdaMetafactory for public getters in public classes (standard POJOs), reflection
     * otherwise.
     */
    private static Accessor getterAccessor(Method m) {
        Accessor acc = null;
        if (Modifier.isPublic(m.getModifiers()) && Modifier.isPublic(m.getDeclaringClass().getModifiers())) {
            acc = tryLambdaAccessor(m.getDeclaringClass(), m.getName(), m.getReturnType());
        }
        return acc == null ? new MethodAccessor(m) : acc;
    }

    /** A public field is written when it is an instance, non-transient member not covered by a getter nor hidden. */
    private static boolean isFieldCandidate(Field f, java.util.Set<String> getterProps, java.util.Set<String> hiddenProps) {
        int mods = f.getModifiers();
        return !Modifier.isStatic(mods) && !Modifier.isTransient(mods)
                && !f.isAnnotationPresent(jakarta.json.bind.annotation.JsonbTransient.class)
                && !getterProps.contains(f.getName()) && !hidesField(hiddenProps, f.getName());
    }

    /**
     * Whether a hidden property is the one of the field {@code fieldName}: the same name, or the name that the
     * accessors of the field give its property ({@code getSSN} gives {@code sSN}, the name of the field
     * {@code SSN}), as {@link #findFieldByName} pairs them.
     */
    static boolean hidesField(java.util.Set<String> hiddenProps, String fieldName) {
        if (hiddenProps.contains(fieldName)) return true;
        return fieldName.length() >= 2 && Character.isUpperCase(fieldName.charAt(0))
                && Character.isUpperCase(fieldName.charAt(1)) && hiddenProps.contains(decapitalize(fieldName));
    }

    /**
     * The properties of the {@code @JsonbTransient} methods that the bean naming rule does not take for accessors
     * because a character other than a capital follows {@code get}, {@code is} or {@code set} ({@code geteMail},
     * {@code get_id}, {@code setpRole}): java.beans names the property after the rest of the name, so the field of
     * that name is hidden, as it is by an accessor of the usual shape.
     */
    static java.util.Set<String> transientMisnamedAccessorProperties(Class<?> type) {
        java.util.Set<String> props = new java.util.HashSet<>();
        for (Method m : accessorCandidates(type)) {
            String prop = misnamedAccessorProperty(m);
            if (prop != null && isTransientAccessor(type, m)) props.add(prop);
        }
        return props;
    }

    private static String misnamedAccessorProperty(Method m) {
        String n = m.getName();
        int prefix;
        if (n.startsWith("get") && m.getParameterCount() == 0 && m.getReturnType() != void.class) {
            prefix = 3;
        } else if (n.startsWith("is") && m.getParameterCount() == 0
                && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
            prefix = 2;
        } else if (n.startsWith("set") && m.getParameterCount() == 1) {
            prefix = 3;
        } else {
            return null;
        }
        if (n.length() <= prefix || Character.isUpperCase(n.charAt(prefix))) return null;
        return n.substring(prefix);
    }

    /**
     * Applies the PropertyVisibilityStrategy if one is configured (config or {@code @JsonbVisibility}). §4.6.1: the
     * strategy decides for every field, so the non-public ones are candidates too.
     */
    private void applyVisibilityStrategy(Class<?> type, java.util.Set<String> getterProps,
                                         java.util.Set<String> hiddenProps, List<Property> props) {
        var visibility = effectiveVisibility(type);
        if (visibility == null) return;
        var covered = new java.util.HashSet<>(getterProps);
        for (Property pr : props) {
            if (pr.accessor instanceof FieldAccessor(Field field)) covered.add(field.getName());
        }
        addNonPublicFields(type, covered, hiddenProps, props);
        props.removeIf(pr -> !isVisibleByStrategy(visibility, type, pr));
    }

    /**
     * Adds the non-public instance fields of the hierarchy that no getter nor public field already covers, the
     * most specific declaration of a name first; a field that cannot be made accessible is left out.
     */
    private void addNonPublicFields(Class<?> type, java.util.Set<String> covered, java.util.Set<String> hiddenProps,
                                    List<Property> props) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isPublic(f.getModifiers()) && !f.isSynthetic()
                        && isFieldCandidate(f, covered, hiddenProps) && f.trySetAccessible()) {
                    props.add(fieldProperty(type, f));
                    covered.add(f.getName());
                }
            }
        }
    }

    private Property fieldProperty(Class<?> type, Field f) {
        f.trySetAccessible();
        String name = jsonbName(f, f.getName());
        boolean nillable = computeNillable(null, f, type);
        BindingWriter w = customAdapterWriter(f, null)
                .or(() -> customSerializerWriter(f, null))
                .or(() -> dateWriter(f.getType(), f, type))
                .or(() -> globalDateWriter(f.getType()))
                .or(() -> numberWriter(f.getType(), f, type))
                .orElseGet(() -> memberWriter(f.getGenericType()));
        return new Property(name, new FieldAccessor(f), w, nillable);
    }

    /** Detects duplicates on the final JSON name. */
    private static void rejectDuplicateNames(Class<?> type, List<Property> props) {
        var names = new java.util.HashSet<String>();
        for (var pr : props) {
            if (!names.add(pr.name)) {
                throw new JsonbException("Duplicate JSON property name '" + pr.name + "' on " + type);
            }
        }
    }

    private jakarta.json.bind.config.PropertyVisibilityStrategy effectiveVisibility(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            var ann = c.getAnnotation(jakarta.json.bind.annotation.JsonbVisibility.class);
            if (ann != null) {
                try { return ann.value().getDeclaredConstructor().newInstance(); }
                catch (Exception e) { throw new JsonbException("Cannot instantiate @JsonbVisibility " + ann.value(), e); }
            }
        }
        // Walk superclass chain for package visibility (anonymous inner classes inherit from the parent)
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            var fromPackage = packageVisibility(c);
            if (fromPackage != null) return fromPackage;
        }
        return propertyVisibilityStrategy;
    }

    /**
     * Reads the {@code @JsonbVisibility} declared on the package of the class. {@link Package#getAnnotation} loads the
     * package-info class through the package's own class loader, module path included.
     */
    private jakarta.json.bind.config.PropertyVisibilityStrategy packageVisibility(Class<?> type) {
        var pkg = type.getPackage();
        if (pkg == null) return null;
        var pann = pkg.getAnnotation(jakarta.json.bind.annotation.JsonbVisibility.class);
        if (pann != null) {
            try { return pann.value().getDeclaredConstructor().newInstance(); }
            catch (Exception e) { throw new JsonbException("Cannot instantiate package @JsonbVisibility " + pann.value(), e); }
        }
        return null;
    }

    private static boolean isVisibleByStrategy(jakarta.json.bind.config.PropertyVisibilityStrategy s, Class<?> type, Property pr) {
        // Spec §4.5: consult BOTH the underlying field (if present) AND the method.
        // A property is visible if either returns true (OR logic).
        if (pr.accessor instanceof FieldAccessor(Field field)) {
            return s.isVisible(field);
        }
        if (pr.accessor instanceof MethodAccessor(Method method)) {
            boolean methodVisible = s.isVisible(method);
            // Look up the underlying field by bean property name
            String propName = beanPropertyOf(method);
            if (propName != null) {
                Field f = findFieldByName(type, propName);
                if (f != null) return methodVisible || s.isVisible(f);
            }
            return methodVisible;
        }
        return true;
    }

    /**
     * Applies the order:
     * <ol>
     *   <li>Properties in @JsonbPropertyOrder in declared order ;</li>
     *   <li>other properties sorted via {@link jakarta.json.bind.config.PropertyOrderStrategy}
     *       (LEXICOGRAPHICAL = default, REVERSE, ANY = insertion order).</li>
     * </ol>
     */
    private void applyPropertyOrder(Class<?> type, List<Property> props) {
        var order = typeAnnotation(type, jakarta.json.bind.annotation.JsonbPropertyOrder.class);
        String[] explicit = order == null ? new String[0] : order.value();
        // Resolve explicit names through naming strategy: @JsonbPropertyOrder names
        // may refer either to the property name (camelCase) or the JSON name. We accept both.
        // Compare the final JSON name; if the user annotated with the JSON name, OK; otherwise try
        // the untransformed property name.
        var byName = new java.util.LinkedHashMap<String, Property>();
        for (var p : props) byName.put(p.name, p);
        var ordered = new ArrayList<Property>(props.size());
        for (String n : explicit) {
            Property p = byName.remove(n);
            if (p == null) {
                // Try with the naming strategy applied
                String transformed = applyNamingStrategy(n, false);
                p = byName.remove(transformed);
            }
            if (p != null) ordered.add(p);
        }
        var rest = new ArrayList<>(byName.values());
        String strat = propertyOrderStrategy;
        // Default JSON-B 3.0 §4.4: LEXICOGRAPHICAL.
        if (strat == null) strat = "LEXICOGRAPHICAL";
        // Group by declaring class (parent → child) for class hierarchy ordering
        var byClass = new java.util.LinkedHashMap<Class<?>, java.util.List<Property>>();
        // Build the super→sub chain
        var chain = new ArrayList<Class<?>>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) chain.add(c);
        java.util.Collections.reverse(chain);
        for (Class<?> c : chain) byClass.put(c, new ArrayList<>());
        for (Property pr : rest) {
            Class<?> dc = declaringClassOf(pr, type);
            byClass.computeIfAbsent(dc, k -> new ArrayList<>()).add(pr);
        }
        for (var group : byClass.values()) {
            sortGroup(group, strat);
            ordered.addAll(group);
        }
        props.clear();
        props.addAll(ordered);
    }

    private static void sortGroup(List<Property> group, String strategy) {
        switch (strategy) {
            case "LEXICOGRAPHICAL" -> group.sort(java.util.Comparator.comparing(p -> p.name));
            case "REVERSE" -> group.sort(java.util.Comparator.<Property, String>comparing(p -> p.name).reversed());
            default -> {
                // ANY (and any unknown strategy): keep the declaration order.
            }
        }
    }

    private static Class<?> declaringClassOf(Property pr, Class<?> fallback) {
        if (pr.accessor instanceof FieldAccessor(Field field)) return field.getDeclaringClass();
        if (pr.accessor instanceof MethodAccessor(Method method)) {
            Class<?> declaring = method.getDeclaringClass();
            return declaring.isInterface() ? firstImplementor(declaring, fallback) : declaring;
        }
        return fallback;
    }

    /** The most general class of {@code type}'s superclass chain that implements {@code itf}: its default getters sort with it. */
    private static Class<?> firstImplementor(Class<?> itf, Class<?> type) {
        Class<?> found = type;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            if (itf.isAssignableFrom(c)) found = c;
        }
        return found;
    }

    /**
     * Applies the JSON-B 3.0 §4.1.1 naming strategy to a name already determined by
     * bean convention (or by @JsonbProperty/JsonbPropertyOrder, which take priority).
     *
     * <p>If {@code annotated} is true (the name comes from an explicit annotation),
     * no transformation is applied — the annotation has absolute priority.</p>
     */
    String applyNamingStrategy(String name, boolean annotated) {
        return annotated ? name : propertyNames.jsonName(name);
    }

    String propertyOrderStrategy() { return propertyOrderStrategy; }

    jakarta.json.bind.config.PropertyVisibilityStrategy propertyVisibilityStrategy() { return propertyVisibilityStrategy; }

    /**
     * JSON-B 3.0 §4.7: if {@code @JsonbTransient} appears on a member (field/getter/setter)
     * and ANOTHER Jsonb annotation appears on the same member OR on the paired (field/getter/setter)
     * member of the same property, it's an invalid combination → JsonbException.
     */
    static void validateTransientCombinations(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                validateTransientProperty(type, c, f);
            }
        }
    }

    private static void validateTransientProperty(Class<?> type, Class<?> declaring, Field f) {
        String prop = f.getName();
        Method getter = findAccessor(declaring, prop, true);
        Method setter = findAccessor(declaring, prop, false);
        boolean anyTransient = carriesJsonbTransient(f) || carriesJsonbTransient(getter) || carriesJsonbTransient(setter);
        if (!anyTransient) return;
        for (var member : new java.lang.reflect.AnnotatedElement[] {f, getter, setter}) {
            var other = member == null ? null : otherJsonbAnnotation(member);
            if (other != null) {
                throw new JsonbException("JSON-B §4.7 : property '" + prop + "' on " + type
                        + " has @JsonbTransient combined with " + other.getSimpleName());
            }
        }
    }

    private static boolean carriesJsonbTransient(java.lang.reflect.AnnotatedElement member) {
        return member != null && member.isAnnotationPresent(jakarta.json.bind.annotation.JsonbTransient.class);
    }

    /** The first JSON-B annotation of {@code member} other than {@code @JsonbTransient}, or {@code null}. */
    private static Class<? extends java.lang.annotation.Annotation> otherJsonbAnnotation(java.lang.reflect.AnnotatedElement member) {
        for (var ann : member.getAnnotations()) {
            var atype = ann.annotationType();
            if (atype.getPackageName().startsWith("jakarta.json.bind")
                    && atype != jakarta.json.bind.annotation.JsonbTransient.class) {
                return atype;
            }
        }
        return null;
    }

    private static Method findAccessor(Class<?> c, String prop, boolean isGetter) {
        String cap = Character.toUpperCase(prop.charAt(0)) + prop.substring(1);
        for (Method m : c.getDeclaredMethods()) {
            if (isGetter) {
                if ((m.getName().equals("get" + cap) || m.getName().equals("is" + cap)) && m.getParameterCount() == 0) return m;
            } else {
                if (m.getName().equals("set" + cap) && m.getParameterCount() == 1) return m;
            }
        }
        return null;
    }

    /**
     * Calculates the nillable status of a property:
     * <ol>
     *   <li>@JsonbProperty(nillable=true) or explicit @JsonbNillable → true (annotation wins)</li>
     *   <li>@JsonbNillable(false) explicite → false (annotation gagne)</li>
     *   <li>type level @JsonbNillable → true</li>
     *   <li>package level @JsonbNillable → true</li>
     *   <li>JsonbConfig.NULL_VALUES → true</li>
     *   <li>Sinon → false (default : omit)</li>
     * </ol>
     */
    private boolean computeNillable(Method getter, Field underlying, Class<?> type) {
        // Direct annotations on the member, then on the type chain, then on the packages.
        var direct = directNillable(getter).or(() -> directNillable(underlying));
        if (direct.isPresent()) return direct.get();
        var ann = typeAnnotation(type, jakarta.json.bind.annotation.JsonbNillable.class);
        if (ann == null) ann = packageAnnotation(type, jakarta.json.bind.annotation.JsonbNillable.class);
        return ann == null ? writeNullValues : ann.value();
    }

    // JsonbProperty.nillable() is deprecated in JSON-B 3.0 but still part of the specification: the implementation honours it
    @SuppressWarnings("java:S1874")
    private static java.util.Optional<Boolean> directNillable(java.lang.reflect.AnnotatedElement el) {
        if (el == null) return java.util.Optional.empty();
        var n = el.getAnnotation(jakarta.json.bind.annotation.JsonbNillable.class);
        if (n != null) return java.util.Optional.of(n.value());
        var p = el.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
        if (p != null && p.nillable()) return java.util.Optional.of(Boolean.TRUE);
        return java.util.Optional.empty();
    }

    /**
     * Looks up a field (public, protected, package, private) on the class or its parents. A name that comes from an
     * accessor ({@code getSSN} gives {@code sSN}, decapitalised without the java.beans exception) also finds the
     * field the java.beans rule pairs with that accessor: {@code SSN}, when the first two letters are capitals.
     */
    static Field findFieldByName(Class<?> type, String name) {
        Field direct = declaredFieldByName(type, name);
        if (direct != null || name.length() < 2
                || !Character.isLowerCase(name.charAt(0)) || !Character.isUpperCase(name.charAt(1))) {
            return direct;
        }
        return declaredFieldByName(type, Character.toUpperCase(name.charAt(0)) + name.substring(1));
    }

    private static Field declaredFieldByName(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try { return c.getDeclaredField(name); }
            catch (NoSuchFieldException _) { /* not declared here: look in the superclass */ }
        }
        return null;
    }

    /**
     * Looks up {@code @JsonbTypeInfo} on {@code type} or its supertypes (interfaces and
     * superclasses). Spec §4.8: it may be declared on the parent sealed interface.
     *
     * <p>For a linear inheritance chain (A → B → C where each interface carries
     * @JsonbTypeInfo), returns the CLOSEST annotation (the most specific one).
     * Throws {@link JsonbException} only when multiple sibling interfaces carry
     * the annotation independently (true multiple inheritance — TCK
     * {@code TypeInfoExceptionsTest.testSerializeTypeInfoMultiInheritance}).</p>
     */
    static jakarta.json.bind.annotation.JsonbTypeInfo findTypeInfo(Class<?> type) {
        if (type == null || type == Object.class) return null;
        var direct = type.getAnnotation(jakarta.json.bind.annotation.JsonbTypeInfo.class);
        if (direct != null) return direct;
        var fromParents = typeInfoOfDirectParents(type);
        if (fromParents != null) return fromParents;
        // No direct annotation: search recursively through the ancestors.
        for (Class<?> i : type.getInterfaces()) {
            var f = findTypeInfo(i);
            if (f != null) return f;
        }
        return findTypeInfo(type.getSuperclass());
    }

    /**
     * The {@code @JsonbTypeInfo} carried by the direct interfaces and the superclass of {@code type}, or
     * {@code null}. If several of them carry a different one, multiple inheritance is not supported.
     */
    // Identity on purpose: the very same @JsonbTypeInfo declaration, reached through two parents, is no conflict.
    @SuppressWarnings("ReferenceEquality")
    private static jakarta.json.bind.annotation.JsonbTypeInfo typeInfoOfDirectParents(Class<?> type) {
        java.util.List<Class<?>> parents = new java.util.ArrayList<>(java.util.List.of(type.getInterfaces()));
        if (type.getSuperclass() != null && type.getSuperclass() != Object.class) parents.add(type.getSuperclass());
        jakarta.json.bind.annotation.JsonbTypeInfo found = null;
        for (Class<?> parent : parents) {
            var d = parent.getAnnotation(jakarta.json.bind.annotation.JsonbTypeInfo.class);
            if (d != null && found != null && d != found) {
                throw new JsonbException("Multi-inheritance of @JsonbTypeInfo is not supported on " + type.getName());
            }
            if (d != null) found = d;
        }
        return found;
    }

    /**
     * Collects the full {@code @JsonbTypeInfo} chain in
     * <strong>parent → child</strong> order (most general first). Used to write
     * cascading discriminators (MultipleTypeInfoTest).
     */
    static java.util.List<jakarta.json.bind.annotation.JsonbTypeInfo> typeInfoChain(Class<?> type) {
        java.util.List<jakarta.json.bind.annotation.JsonbTypeInfo> chain = new java.util.ArrayList<>();
        // Linear walk: at each level, take the closest direct annotation
        // (from type toward ancestors) and add it to the chain.
        Class<?> current = type;
        while (current != null && current != Object.class) {
            var direct = current.getAnnotation(jakarta.json.bind.annotation.JsonbTypeInfo.class);
            if (direct != null) chain.add(0, direct); // parent first
            // Look in direct interfaces
            for (Class<?> i : current.getInterfaces()) {
                addChainFromInterface(i, chain);
            }
            current = current.getSuperclass();
        }
        return chain;
    }

    private static void addChainFromInterface(Class<?> i, java.util.List<jakarta.json.bind.annotation.JsonbTypeInfo> chain) {
        var direct = i.getAnnotation(jakarta.json.bind.annotation.JsonbTypeInfo.class);
        if (direct != null && !chain.contains(direct)) chain.add(0, direct);
        for (Class<?> p : i.getInterfaces()) {
            addChainFromInterface(p, chain);
        }
    }

    /**
     * §4.8 validations for {@code @JsonbTypeInfo} before writing/reading:
     * <ul>
     *   <li>each alias must point to an assignable subtype</li>
     *   <li>the {@code key} must not collide with a class property name</li>
     * </ul>
     */
    static void validateTypeInfo(Class<?> type, jakarta.json.bind.annotation.JsonbTypeInfo info) {
        if (info == null) return;
        // Find the class that directly CARRIES the annotation.
        Class<?> bearer = bearerOfTypeInfo(type, info);
        if (bearer != null) {
            for (var sub : info.value()) {
                if (!bearer.isAssignableFrom(sub.type())) {
                    throw new JsonbException("@JsonbSubtype alias '" + sub.alias() + "' references "
                            + sub.type().getName() + " which is not a subtype of " + bearer.getName());
                }
            }
        }
        // Check collision of the discriminator key with a class property.
        String key = info.key();
        if (hasInstanceProperty(type, key)) {
            throw new JsonbException("@JsonbTypeInfo key '" + key
                    + "' collides with a property on " + type.getName());
        }
    }

    /** True if {@code type} has a public instance field or getter for the property {@code name}. */
    private static boolean hasInstanceProperty(Class<?> type, String name) {
        for (java.lang.reflect.Field f : type.getFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getName().equals(name)) return true;
        }
        for (Method m : type.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) && name.equals(beanPropertyOf(m))) return true;
        }
        return false;
    }

    /**
     * Looks in {@code info.value()} for the alias corresponding to a subtype
     * assignable from {@code concrete}. Returns null if there is no match (which
     * can happen for intermediate levels in a cascade, e.g. Animal/Dog interfaces
     * without a direct subtype).
     */
    private static String aliasFor(jakarta.json.bind.annotation.JsonbTypeInfo info, Class<?> concrete) {
        for (var sub : info.value()) {
            if (sub.type().isAssignableFrom(concrete)) return sub.alias();
        }
        return null;
    }

    // Identity on purpose: the class that declares this very annotation, not one with an equal one.
    @SuppressWarnings("ReferenceEquality")
    private static Class<?> bearerOfTypeInfo(Class<?> type, jakarta.json.bind.annotation.JsonbTypeInfo info) {
        if (type == null || type == Object.class) return null;
        if (type.getAnnotation(jakarta.json.bind.annotation.JsonbTypeInfo.class) == info) return type;
        for (Class<?> i : type.getInterfaces()) {
            var b = bearerOfTypeInfo(i, info);
            if (b != null) return b;
        }
        return bearerOfTypeInfo(type.getSuperclass(), info);
    }

    /**
     * Polymorphic writer: for each {@code value}, identifies the matching alias in
     * {@code typeInfo.value()}, writes {@code @key:alias}, then serializes the
     * members of the concrete class.
     */
    private BindingWriter polymorphicWriter(jakarta.json.bind.annotation.JsonbTypeInfo info) {
        return (g, value) -> {
            if (value == null) { g.writeNull(); return; }
            Class<?> concrete = value.getClass();
            // §4.8 validations on the first annotation encountered.
            validateTypeInfo(concrete, info);
            subtypeWriters.get(concrete).write(g, value);
        };
    }

    /** The writer of each concrete class written below a {@code @JsonbTypeInfo}, built once per class. */
    private final OwnedClassCache<BindingWriter> subtypeWriters = new OwnedClassCache<>(this::subtypeWriter);

    /**
     * The writer of {@code concrete} below a {@code @JsonbTypeInfo}: the adapter or serializer the class declares,
     * which writes the whole value (BUG-20261210-27), else its discriminators then the properties of the same record or
     * bean written on its own (BUG-20261210-22). The adapter or serializer the configuration registers for the class
     * comes first, as where the class is written as itself (BUG-20261210-117).
     */
    private BindingWriter subtypeWriter(Class<?> concrete) {
        var configured = configuredWriterFor(concrete);
        if (configured != null) return configured;
        Class<?> bearer = codecBearer(concrete);
        if (bearer != null) return guardedCodec(bearer, () -> subtypeMembersWriter(concrete));
        return subtypeMembersWriter(concrete);
    }

    /** The discriminators of {@code concrete} below its {@code @JsonbTypeInfo}, then its properties. */
    private BindingWriter subtypeMembersWriter(Class<?> concrete) {
        // Cascade: each (key, alias) pair of the @JsonbTypeInfo chain, from the most general ancestor to the most
        // specific child (MultipleTypeInfoTest.testMultipleTypeInfoPropertySerialization).
        var discriminators = new ArrayList<java.util.Map.Entry<String, String>>();
        for (var ann : typeInfoChain(concrete)) {
            String alias = aliasFor(ann, concrete);
            if (alias != null) discriminators.add(java.util.Map.entry(ann.key(), alias));
        }
        List<Property> props = concrete.isRecord() ? propertiesFromRecord(concrete) : List.copyOf(pojoProperties(concrete));
        return (g, value) -> {
            g.writeStartObject();
            for (var d : discriminators) g.write(d.getKey(), d.getValue());
            for (Property p : props) writeProperty(g, p, value);
            g.writeEnd();
        };
    }

    private List<Property> propertiesFromRecord(Class<?> type) {
        RecordComponent[] comps = type.getRecordComponents();
        var props = new ArrayList<Property>(comps.length);
        for (RecordComponent c : comps) {
            if (isJsonbTransient(c)) continue;
            Method accessor = c.getAccessor();
            // §R-6 — record accessors are ALWAYS public. publicLookup() resolves
            // them without setAccessible or opens on the consumer side.
            // P6.1 — prefer LambdaMetafactory (Function<Object,Object>) which
            // produces inline-friendly code equivalent to a direct getter after
            // warmup; fallback to MethodHandle then reflection.
            Accessor acc = tryLambdaAccessor(type, accessor.getName(), c.getType());
            if (acc == null) {
                try {
                    java.lang.invoke.MethodHandle mh = java.lang.invoke.MethodHandles.publicLookup()
                            .findVirtual(type, accessor.getName(),
                                    java.lang.invoke.MethodType.methodType(c.getType()));
                    acc = new MhAccessor(mh);
                } catch (NoSuchMethodException | IllegalAccessException _) {
                    // Reflection fallback if publicLookup fails (non-exported record).
                    accessor.trySetAccessible();
                    acc = new MethodAccessor(accessor);
                }
            }
            String name = jsonbName(c, c.getName());
            boolean nillable = componentNillable(type, c);
            BindingWriter w = componentWriter(type, c);
            props.add(new Property(name, acc, w, nillable));
        }
        applyRecordPropertyOrder(type, props);
        return props;
    }

    /**
     * True if the {@link RecordComponent}, its accessor or its field carries {@code @JsonbTransient}, or the
     * accessor implements an interface method that does.
     * Spec §4.7: the annotation may be present on the component itself or on the
     * accessor method (synthetic for records).
     */
    static boolean isJsonbTransient(RecordComponent c) {
        return componentAnnotation(c, jakarta.json.bind.annotation.JsonbTransient.class) != null
                || isTransientAccessor(c.getDeclaringRecord(), c.getAccessor());
    }

    /**
     * Where the annotations of a record component are found, in this order: its accessor, its private field, the
     * component itself. An annotation written on a component lands on the field and on the accessor the compiler
     * writes (JLS 8.10.3); when the record declares the accessor itself, it lands on the field only, and an
     * annotation the accessor declares wins over the component's (BUG-20261212-34). The annotation processor looks
     * in the same order ({@code RestBindings.componentMembers}).
     */
    static java.lang.reflect.AnnotatedElement[] componentMembers(RecordComponent c) {
        Field field;
        try {
            field = c.getDeclaringRecord().getDeclaredField(c.getName());
        } catch (NoSuchFieldException _) {
            field = null; // every record component has its field: never reached
        }
        return field == null
                ? new java.lang.reflect.AnnotatedElement[] {c.getAccessor(), c}
                : new java.lang.reflect.AnnotatedElement[] {c.getAccessor(), field, c};
    }

    /** The first {@code annotationType} annotation of {@link #componentMembers}, or {@code null}. */
    static <A extends java.lang.annotation.Annotation> A componentAnnotation(RecordComponent c,
                                                                            Class<A> annotationType) {
        for (var member : componentMembers(c)) {
            A a = member.getAnnotation(annotationType);
            if (a != null) return a;
        }
        return null;
    }

    /** The first non-empty {@code @JsonbProperty} name of {@link #componentMembers}, or {@code null}. */
    static String componentPropertyName(RecordComponent c) {
        for (var member : componentMembers(c)) {
            var prop = member.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
            if (prop != null && !prop.value().isEmpty()) return prop.value();
        }
        return null;
    }

    /** Renaming via {@code @JsonbProperty(name)} on a component; fallback {@code defaultName}. */
    private String jsonbName(RecordComponent c, String defaultName) {
        String name = componentPropertyName(c);
        return name != null ? applyNamingStrategy(name, true) : applyNamingStrategy(defaultName, false);
    }

    /** Renaming via {@code @JsonbProperty(name)} on a field; fallback {@code defaultName}. */
    private String jsonbName(Field f, String defaultName) {
        var prop = f.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
        if (prop != null && !prop.value().isEmpty()) return applyNamingStrategy(prop.value(), true);
        return applyNamingStrategy(defaultName, false);
    }

    /** Renaming via {@code @JsonbProperty(name)} on a method, its paired setter, or the underlying field. */
    String jsonbNameFromMethod(Method m, String defaultName) {
        Method annotated = overriddenWith(m, jakarta.json.bind.annotation.JsonbProperty.class);
        var prop = annotated == null ? null : annotated.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
        if (prop != null && !prop.value().isEmpty()) return applyNamingStrategy(prop.value(), true);
        // Also search the paired setter and the underlying field (spec §4.1.2).
        Class<?> declaring = m.getDeclaringClass();
        Field underlying = findFieldByName(declaring, defaultName);
        if (underlying != null) {
            var fp = underlying.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
            if (fp != null && !fp.value().isEmpty()) return applyNamingStrategy(fp.value(), true);
        }
        // Paired setter
        for (Method other : declaring.getDeclaredMethods()) {
            if (other.getName().equals("set" + Character.toUpperCase(defaultName.charAt(0)) + defaultName.substring(1))
                    && other.getParameterCount() == 1) {
                var sp = other.getAnnotation(jakarta.json.bind.annotation.JsonbProperty.class);
                if (sp != null && !sp.value().isEmpty()) return applyNamingStrategy(sp.value(), true);
                break;
            }
        }
        return applyNamingStrategy(defaultName, false);
    }

    /**
     * JavaBean convention §3.7: {@code getXxx} → {@code xxx}; {@code isXxx} (boolean
     * only) → {@code xxx}. Returns {@code null} if the method is not an accessor.
     */
    static String beanPropertyOf(Method m) {
        String n = m.getName();
        if (n.startsWith("get") && n.length() > 3 && Character.isUpperCase(n.charAt(3))) {
            return decapitalize(n.substring(3));
        }
        if (n.startsWith("is") && n.length() > 2 && Character.isUpperCase(n.charAt(2))
                && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
            return decapitalize(n.substring(2));
        }
        return null;
    }

    /** JavaBean convention: {@code setXxx} → {@code xxx}. */
    static String beanSetterOf(Method m) {
        String n = m.getName();
        if (n.startsWith("set") && n.length() > 3 && Character.isUpperCase(n.charAt(3))
                && m.getParameterCount() == 1) {
            return decapitalize(n.substring(3));
        }
        return null;
    }

    private static String decapitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static void writeObject(JsonGenerator g, Object value, List<Property> props) {
        if (value == null) { g.writeNull(); return; }
        g.writeStartObject();
        for (Property p : props) {
            writeProperty(g, p, value);
        }
        g.writeEnd();
    }

    /** Writes the property {@code p} of {@code value}. */
    private static void writeProperty(JsonGenerator g, Property p, Object value) {
        if (!writePrimitive(g, p, value)) {
            Object v = readProperty(p, value, "Failed to read property ");
            // Spec §3.14.2: null members omitted by default; Optional.empty() = semantic absence.
            writeMember(g, p, v, isAbsent(v));
        }
    }

    /**
     * P6.2 — primitive fast path (no boxing): primitives cannot be null, they are emitted directly.
     * The instanceof order follows the frequency of the types. Returns false for any other accessor.
     */
    private static boolean writePrimitive(JsonGenerator g, Property p, Object value) {
        Accessor accessor = p.accessor;
        if (accessor instanceof LongAccessor(var fn)) {
            g.write(p.name, fn.applyAsLong(value));
            return true;
        }
        if (accessor instanceof IntAccessor(var fn)) {
            g.write(p.name, fn.applyAsInt(value));
            return true;
        }
        if (accessor instanceof DoubleAccessor(var fn)) {
            g.write(p.name, fn.applyAsDouble(value));
            return true;
        }
        if (accessor instanceof BooleanAccessor(var fn)) {
            g.write(p.name, fn.test(value));
            return true;
        }
        return false;
    }

    private static Object readProperty(Property p, Object target, String failure) {
        try {
            return p.accessor.read(target);
        } catch (Throwable t) {
            throw AccessFailures.wrap(failure + p.name, target == null ? null : target.getClass(), t);
        }
    }

    /** A null value or an empty {@code Optional}, {@code OptionalInt}, {@code OptionalLong} or {@code OptionalDouble}. */
    private static boolean isAbsent(Object v) {
        // An instanceof chain rather than a pattern switch: this runs for every member written.
        return v == null
                || (v instanceof java.util.Optional<?> opt && opt.isEmpty())
                || (v instanceof java.util.OptionalInt oi && oi.isEmpty())
                || (v instanceof java.util.OptionalLong ol && ol.isEmpty())
                || (v instanceof java.util.OptionalDouble od && od.isEmpty());
    }

    /** Writes a member, or, when its value is absent, a JSON null only if the property is nillable (§4.3.3). */
    private static void writeMember(JsonGenerator g, Property p, Object v, boolean absent) {
        if (absent) {
            if (p.nillable) {
                g.writeKey(p.name);
                g.writeNull();
            }
            return;
        }
        g.writeKey(p.name);
        p.writer.write(g, v);
    }

    @FunctionalInterface
    private interface Accessor {
        Object read(Object target) throws Throwable; // NOSONAR java:S112 - MethodHandle.invoke declares Throwable, and this contract wraps it
    }

    private record MethodAccessor(Method m) implements Accessor {
        @Override
        public Object read(Object target) throws Throwable { return m.invoke(target); }
    }

    /**
     * Accessor via {@link java.lang.invoke.MethodHandle} — used for records
     * (public canonical accessors) to avoid {@code setAccessible} and {@code opens}.
     * {@code invoke} on a pre-bound MethodHandle is faster than {@code Method.invoke}
     * and compatible with strict Java Modules.
     */
    private record MhAccessor(java.lang.invoke.MethodHandle mh) implements Accessor {
        @Override
        public Object read(Object target) throws Throwable { return mh.invoke(target); }
    }

    /**
     * P6.1 — Accessor via {@link java.util.function.UnaryOperator} produced by
     * {@link java.lang.invoke.LambdaMetafactory}. HotSpot inlines this site as
     * a direct getter call after warmup; no varargs cast or intermediate boxing
     * (except the automatic valueOf on primitive returns).
     * Fallback to {@link MhAccessor} or {@link MethodAccessor} if the public
     * lookup cannot generate the lambda (class/package not accessible).
     */
    private record LambdaAccessor(java.util.function.UnaryOperator<Object> f) implements Accessor {
        @Override
        public Object read(Object target) { return f.apply(target); }
    }

    /**
     * P6.2 — Primitive-typed accessors via {@link java.lang.invoke.LambdaMetafactory}
     * on the standard {@code java.util.function} SAMs ({@code ToLongFunction},
     * {@code ToIntFunction}, {@code ToDoubleFunction}, {@code Predicate}).
     * The {@link #writeObject} hot path does an {@code instanceof} and calls
     * {@code applyAsLong/Int/Double} or {@code test} directly, emitting the
     * primitive value without boxing.
     * {@link #read(Object)} remains compatible (boxing via {@code Long.valueOf}
     * etc.) for polymorphic paths (visibility, ordering, etc.).
     */
    private record LongAccessor(java.util.function.ToLongFunction<Object> fn) implements Accessor {
        @Override
        public Object read(Object target) { return Long.valueOf(fn.applyAsLong(target)); }
    }
    private record IntAccessor(java.util.function.ToIntFunction<Object> fn) implements Accessor {
        @Override
        public Object read(Object target) { return Integer.valueOf(fn.applyAsInt(target)); }
    }
    private record DoubleAccessor(java.util.function.ToDoubleFunction<Object> fn) implements Accessor {
        @Override
        public Object read(Object target) { return Double.valueOf(fn.applyAsDouble(target)); }
    }
    private record BooleanAccessor(java.util.function.Predicate<Object> fn) implements Accessor {
        @Override
        public Object read(Object target) { return Boolean.valueOf(fn.test(target)); }
    }

    /**
     * Attempts to produce a {@link LambdaAccessor} via {@link java.lang.invoke.LambdaMetafactory}.
     * For primitive types ({@code long}/{@code int}/{@code double}/{@code boolean}),
     * prefers a typed accessor ({@link LongAccessor}/{@link IntAccessor}/
     * {@link DoubleAccessor}/{@link BooleanAccessor}) that avoids boxing in the
     * {@code writeObject} hot path (P6.2).
     * Returns {@code null} if the class is not publicly accessible or if the
     * metafactory fails (non-exported class, etc.).
     */
    @SuppressWarnings("unchecked")
    private static Accessor tryLambdaAccessor(Class<?> declaring, String methodName, Class<?> returnType) {
        try {
            var lookup = java.lang.invoke.MethodHandles.publicLookup();
            var implMethod = lookup.findVirtual(declaring, methodName,
                    java.lang.invoke.MethodType.methodType(returnType));
            var instMethodType = java.lang.invoke.MethodType.methodType(returnType, declaring);

            // P6.2 — primitive fast path (no boxing) based on the return type.
            if (returnType == long.class) {
                var samType = java.lang.invoke.MethodType.methodType(long.class, Object.class);
                var cs = java.lang.invoke.LambdaMetafactory.metafactory(lookup, "applyAsLong",
                        java.lang.invoke.MethodType.methodType(java.util.function.ToLongFunction.class),
                        samType, implMethod, instMethodType);
                var fn = (java.util.function.ToLongFunction<Object>) cs.getTarget().invokeExact();
                return new LongAccessor(fn);
            }
            if (returnType == int.class) {
                var samType = java.lang.invoke.MethodType.methodType(int.class, Object.class);
                var cs = java.lang.invoke.LambdaMetafactory.metafactory(lookup, "applyAsInt",
                        java.lang.invoke.MethodType.methodType(java.util.function.ToIntFunction.class),
                        samType, implMethod, instMethodType);
                var fn = (java.util.function.ToIntFunction<Object>) cs.getTarget().invokeExact();
                return new IntAccessor(fn);
            }
            if (returnType == double.class) {
                var samType = java.lang.invoke.MethodType.methodType(double.class, Object.class);
                var cs = java.lang.invoke.LambdaMetafactory.metafactory(lookup, "applyAsDouble",
                        java.lang.invoke.MethodType.methodType(java.util.function.ToDoubleFunction.class),
                        samType, implMethod, instMethodType);
                var fn = (java.util.function.ToDoubleFunction<Object>) cs.getTarget().invokeExact();
                return new DoubleAccessor(fn);
            }
            if (returnType == boolean.class) {
                var samType = java.lang.invoke.MethodType.methodType(boolean.class, Object.class);
                var cs = java.lang.invoke.LambdaMetafactory.metafactory(lookup, "test",
                        java.lang.invoke.MethodType.methodType(java.util.function.Predicate.class),
                        samType, implMethod, instMethodType);
                var fn = (java.util.function.Predicate<Object>) cs.getTarget().invokeExact();
                return new BooleanAccessor(fn);
            }

            // Generic Object → Object path (for String, complex types, Optional…).
            // Automatic boxing for the primitives not covered above
            // (short, byte, float, char) via valueOf inserted by LMF.
            var samMethodType = java.lang.invoke.MethodType.methodType(Object.class, Object.class);
            var callsite = java.lang.invoke.LambdaMetafactory.metafactory(
                    lookup,
                    "apply",
                    java.lang.invoke.MethodType.methodType(java.util.function.UnaryOperator.class),
                    samMethodType,
                    implMethod,
                    instMethodType);
            var fn = (java.util.function.UnaryOperator<Object>) callsite.getTarget().invokeExact();
            return new LambdaAccessor(fn);
        } catch (Throwable _) {
            return null; // no lambda accessor: the caller falls back to a method handle
        }
    }

    private record FieldAccessor(Field f) implements Accessor {
        @Override
        public Object read(Object target) throws Throwable { return f.get(target); }
    }

    private record Property(String name, Accessor accessor, BindingWriter writer, boolean nillable) {
    }

    // ============================================================
    // Built-in writers
    // ============================================================

    private static final class Builtins {

        static final BindingWriter STRING = (g, v) -> { if (v == null) g.writeNull(); else g.write((String) v); };

        static final BindingWriter INT = (g, v) -> g.write(((Number) v).intValue());
        static final BindingWriter LONG = (g, v) -> g.write(((Number) v).longValue());
        static final BindingWriter DOUBLE = (g, v) -> g.write(((Number) v).doubleValue());
        static final BindingWriter FLOAT = (g, v) -> g.write(floatNumber(((Number) v).floatValue()));
        static final BindingWriter SHORT = (g, v) -> g.write(((Number) v).intValue());
        static final BindingWriter BYTE = (g, v) -> g.write(((Number) v).intValue());
        static final BindingWriter BIG_DECIMAL = (g, v) -> g.write((BigDecimal) v);
        static final BindingWriter BIG_INTEGER = (g, v) -> g.write((BigInteger) v);

        static final BindingWriter BOOLEAN = (g, v) -> g.write((Boolean) v);
        static final BindingWriter CHAR = (g, v) -> g.write(String.valueOf(v));

        static final BindingWriter UUID_W = (g, v) -> g.write(((UUID) v).toString());
        static final BindingWriter URI_W = (g, v) -> g.write(v.toString());
        static final BindingWriter URL_W = (g, v) -> g.write(v.toString());
        static final BindingWriter PATH_W = (g, v) -> g.write(v.toString());
        static final BindingWriter OPT_INT = (g, v) -> {
            var o = (java.util.OptionalInt) v;
            if (o.isPresent()) g.write(o.getAsInt()); else g.writeNull();
        };
        static final BindingWriter OPT_LONG = (g, v) -> {
            var o = (java.util.OptionalLong) v;
            if (o.isPresent()) g.write(o.getAsLong()); else g.writeNull();
        };
        static final BindingWriter OPT_DOUBLE = (g, v) -> {
            var o = (java.util.OptionalDouble) v;
            if (o.isPresent()) g.write(o.getAsDouble()); else g.writeNull();
        };
        static final BindingWriter ENUM = (g, v) -> g.write(((Enum<?>) v).name());

        static final BindingWriter INSTANT = (g, v) -> g.write(((Instant) v).toString());
        static final BindingWriter LOCAL_DATE = (g, v) -> g.write(((LocalDate) v).format(DateTimeFormatter.ISO_LOCAL_DATE));
        static final BindingWriter LOCAL_TIME = (g, v) -> g.write(((java.time.LocalTime) v).format(DateTimeFormatter.ISO_LOCAL_TIME));
        static final BindingWriter LOCAL_DATETIME = (g, v) -> g.write(((LocalDateTime) v).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        static final BindingWriter OFFSET_DATETIME = (g, v) -> g.write(((OffsetDateTime) v).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        static final BindingWriter OFFSET_TIME = (g, v) -> g.write(((java.time.OffsetTime) v).format(DateTimeFormatter.ISO_OFFSET_TIME));
        static final BindingWriter ZONED_DATETIME = (g, v) -> g.write(((ZonedDateTime) v).format(DateTimeFormatter.ISO_ZONED_DATE_TIME));
        static final BindingWriter DURATION = (g, v) -> g.write(((java.time.Duration) v).toString());
        static final BindingWriter PERIOD = (g, v) -> g.write(((java.time.Period) v).toString());
        static final BindingWriter ZONE_ID = (g, v) -> g.write(((java.time.ZoneId) v).getId());
        static final BindingWriter ZONE_OFFSET = (g, v) -> g.write(((java.time.ZoneOffset) v).getId());
        static final BindingWriter MONTH_DAY = (g, v) -> g.write(((java.time.MonthDay) v).toString());
        static final BindingWriter YEAR_MONTH = (g, v) -> g.write(((java.time.YearMonth) v).toString());
        static final BindingWriter YEAR = (g, v) -> g.write(((java.time.Year) v).toString());
        // JSON-B 3.0 §3.5.1: java.util.Date → ZonedDateTime UTC ISO format
        static final BindingWriter UTIL_DATE = (g, v) -> {
            var d = (java.util.Date) v;
            g.write(d.toInstant().atZone(java.time.ZoneId.of("UTC")).format(DateTimeFormatter.ISO_ZONED_DATE_TIME));
        };
        static final BindingWriter CALENDAR = (g, v) -> {
            var c = (java.util.Calendar) v;
            var zdt = c.toInstant().atZone(c.getTimeZone().toZoneId());
            // JSON-B 3.0 §3.5.1: if time = 00:00:00.000, use ISO_OFFSET_DATE format.
            if (zdt.getHour() == 0 && zdt.getMinute() == 0 && zdt.getSecond() == 0 && zdt.getNano() == 0) {
                g.write(zdt.toLocalDate().atStartOfDay(zdt.getZone()).toOffsetDateTime()
                        .format(DateTimeFormatter.ISO_OFFSET_DATE));
            } else {
                g.write(zdt.format(DateTimeFormatter.ISO_ZONED_DATE_TIME));
            }
        };
        static final BindingWriter TIMEZONE = (g, v) -> g.write(((java.util.TimeZone) v).getID());

        // JSON-B §3.6: JSON-P types go through g.write(JsonValue)
        static final BindingWriter JSON_VALUE = (g, v) -> g.write((jakarta.json.JsonValue) v);

        /** Writers of the types matched exactly (final classes and primitives). */
        private static final java.util.Map<Class<?>, BindingWriter> EXACT = java.util.Map.ofEntries(
                java.util.Map.entry(String.class, STRING),
                java.util.Map.entry(Integer.class, INT), java.util.Map.entry(int.class, INT),
                java.util.Map.entry(Long.class, LONG), java.util.Map.entry(long.class, LONG),
                java.util.Map.entry(Double.class, DOUBLE), java.util.Map.entry(double.class, DOUBLE),
                java.util.Map.entry(Float.class, FLOAT), java.util.Map.entry(float.class, FLOAT),
                java.util.Map.entry(Short.class, SHORT), java.util.Map.entry(short.class, SHORT),
                java.util.Map.entry(Byte.class, BYTE), java.util.Map.entry(byte.class, BYTE),
                java.util.Map.entry(Boolean.class, BOOLEAN), java.util.Map.entry(boolean.class, BOOLEAN),
                java.util.Map.entry(Character.class, CHAR), java.util.Map.entry(char.class, CHAR),
                java.util.Map.entry(BigDecimal.class, BIG_DECIMAL),
                java.util.Map.entry(BigInteger.class, BIG_INTEGER),
                java.util.Map.entry(UUID.class, UUID_W),
                java.util.Map.entry(java.net.URI.class, URI_W),
                java.util.Map.entry(java.net.URL.class, URL_W),
                java.util.Map.entry(java.util.OptionalInt.class, OPT_INT),
                java.util.Map.entry(java.util.OptionalLong.class, OPT_LONG),
                java.util.Map.entry(java.util.OptionalDouble.class, OPT_DOUBLE),
                java.util.Map.entry(Instant.class, INSTANT),
                java.util.Map.entry(LocalDate.class, LOCAL_DATE),
                java.util.Map.entry(java.time.LocalTime.class, LOCAL_TIME),
                java.util.Map.entry(LocalDateTime.class, LOCAL_DATETIME),
                java.util.Map.entry(OffsetDateTime.class, OFFSET_DATETIME),
                java.util.Map.entry(java.time.OffsetTime.class, OFFSET_TIME),
                java.util.Map.entry(ZonedDateTime.class, ZONED_DATETIME),
                java.util.Map.entry(java.time.Duration.class, DURATION),
                java.util.Map.entry(java.time.Period.class, PERIOD),
                java.util.Map.entry(java.time.MonthDay.class, MONTH_DAY),
                java.util.Map.entry(java.time.YearMonth.class, YEAR_MONTH),
                java.util.Map.entry(java.time.Year.class, YEAR));

        static BindingWriter lookup(Class<?> type) {
            if (jakarta.json.JsonValue.class.isAssignableFrom(type)) return JSON_VALUE;
            BindingWriter exact = EXACT.get(type);
            if (exact != null) return exact;
            // Then the types matched with their subtypes, the most specific first.
            if (java.nio.file.Path.class.isAssignableFrom(type)) return PATH_W;
            if (java.time.ZoneOffset.class.isAssignableFrom(type)) return ZONE_OFFSET;
            if (java.time.ZoneId.class.isAssignableFrom(type)) return ZONE_ID;
            if (java.util.Calendar.class.isAssignableFrom(type)) return CALENDAR;
            if (java.util.Date.class.isAssignableFrom(type)) return UTIL_DATE;
            if (java.util.TimeZone.class.isAssignableFrom(type)) return TIMEZONE;
            return null;
        }
    }

    /**
     * The writer of a type JSON-B maps natively (JSON-B 3.0 §3.3 to §3.5), or {@code null}: what
     * {@link io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf} hands the generated bindings, so they map those types exactly
     * as this registry does.
     */
    static BindingWriter builtinWriter(Class<?> type) {
        return Builtins.lookup(type);
    }
}

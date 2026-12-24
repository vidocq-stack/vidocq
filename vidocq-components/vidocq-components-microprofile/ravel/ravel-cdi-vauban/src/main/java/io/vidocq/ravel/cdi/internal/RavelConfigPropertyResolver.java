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
package io.vidocq.ravel.cdi.internal;

import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.inject.Provider;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.ConfigValue;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.lang.reflect.Member;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Resolution logic for a {@code @ConfigProperty} injection point.
 *
 * <p>Shared by the legacy CDI producer {@code RavelConfigProducer} (used by
 * non-CDI unit tests) and the BCE synthetic creator (used by Weld at TCK runtime).</p>
 *
 * <p>MicroProfile Config 3.1 §6.1: a CDI container must support injection of
 * any type for which a {@code Converter} exists.</p>
 */
public final class RavelConfigPropertyResolver {

    private RavelConfigPropertyResolver() {
    }

    /**
     * Resolves the value for a {@code @ConfigProperty} injection point.
     *
     * @param injectionPoint current CDI-provided injection point
     * @return converted value ({@code String}, scalar, {@code Optional<T>},
     *         {@code Provider<T>}, or {@code Supplier<T>})
     */
    public static Object resolve(InjectionPoint injectionPoint) {
        ConfigProperty metadata = injectionPoint.getAnnotated().getAnnotation(ConfigProperty.class);
        if (metadata == null) {
            throw new IllegalArgumentException("@ConfigProperty metadata is required on injection point");
        }
        Member member = injectionPoint.getMember();
        String key = resolvePropertyName(metadata, member);
        Type targetType = injectionPoint.getType();

        if (isOptional(targetType)) {
            return resolveOptional(key, typeArgument(targetType), metadata.defaultValue());
        }
        if (isProvider(targetType)) {
            Type wrapped = typeArgument(targetType);
            return (Provider<?>) () -> resolveRequired(key, wrapped, metadata.defaultValue());
        }
        if (isSupplier(targetType)) {
            Type wrapped = typeArgument(targetType);
            return (Supplier<?>) () -> resolveRequired(key, wrapped, metadata.defaultValue());
        }
        Class<?> clazz = rawClass(targetType);
        // Spec §6.3: direct ConfigValue injection, no Converter involved.
        if (clazz == ConfigValue.class) {
            return resolveConfigValue(key, metadata.defaultValue());
        }
        // OptionalInt/Long/Double: built-in converter already returns empty when
        // the property is missing, so no deployment error.
        if (clazz == OptionalInt.class || clazz == OptionalLong.class || clazz == OptionalDouble.class) {
            return resolvePrimitiveOptional(key, clazz, metadata.defaultValue());
        }
        return resolveRequired(key, targetType, metadata.defaultValue());
    }

    /** §6.3: a missing property gets its {@code defaultValue} in a synthetic {@code ConfigValue}. */
    private static ConfigValue resolveConfigValue(String key, String defaultValue) {
        ConfigValue cv = ConfigProvider.getConfig().getConfigValue(key);
        if (cv != null && cv.getValue() != null) {
            return cv;
        }
        if (!ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue)) {
            return new DefaultedConfigValue(key, defaultValue);
        }
        return cv != null ? cv : new DefaultedConfigValue(key, null);
    }

    private static Object resolvePrimitiveOptional(String key, Class<?> type, String defaultValue) {
        Config config = ConfigProvider.getConfig();
        if (rawValuePresent(config, key)) {
            // §5.3: property is present; return conversion result or primitive empty,
            // without applying defaultValue.
            Optional<?> value = config.getOptionalValue(key, type);
            if (value.isPresent()) {
                return value.get();
            }
            return primitiveEmpty(type);
        }
        if (!ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue)) {
            return convertDefault(config, type, defaultValue);
        }
        return primitiveEmpty(type);
    }

    private static Object primitiveEmpty(Class<?> type) {
        if (type == OptionalInt.class) return OptionalInt.empty();
        if (type == OptionalLong.class) return OptionalLong.empty();
        return OptionalDouble.empty();
    }

    private static Object resolveRequired(String key, Type targetType, String defaultValue) {
        // Spec §5.4: List<T>, Set<T> use comma split + element-wise conversion.
        if (isList(targetType) || isSet(targetType)) {
            return resolveCollection(key, wrappedType(targetType), isSet(targetType), defaultValue);
        }
        Class<?> type = rawClass(targetType);
        Config config = ConfigProvider.getConfig();
        if (rawValuePresent(config, key)) {
            Optional<?> value = config.getOptionalValue(key, type);
            if (value.isPresent()) {
                return value.get();
            }
            // §5.3: converter returned null for a present value -> deployment error
            // for required injection.
            throw new DeploymentException(
                    "Cannot convert config property '" + key + "' to " + type.getName()
                            + " (converter returned null)");
        }
        if (!ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue)) {
            if (defaultValue.isEmpty()) {
                throw new DeploymentException(
                        "Empty defaultValue is invalid for required config property '" + key + "'");
            }
            Object converted = convertDefault(config, type, defaultValue);
            if (converted != null) {
                return converted;
            }
            throw new DeploymentException(
                    "defaultValue for config property '" + key + "' converts to null");
        }
        throw new DeploymentException("Missing required config property '" + key + "' for type " + type.getName());
    }

    private static Optional<?> resolveOptional(String key, Type type, String defaultValue) {
        Config config = ConfigProvider.getConfig();
        if (rawValuePresent(config, key)) {
            // §5.3: property is present; strict conversion, no default fallback.
            return optionalValue(config, key, type);
        }
        if (ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue)) {
            return Optional.empty();
        }
        if (isList(type) || isSet(type)) {
            return Optional.ofNullable(convertCollection(config, wrappedType(type), isSet(type), defaultValue));
        }
        return Optional.ofNullable(convertDefault(config, rawClass(type), defaultValue));
    }

    /**
     * The value of {@code key} converted to {@code type}, empty when the property is missing: a list or a set is
     * converted element by element (§5.4), any other type by its converter.
     */
    static Optional<?> optionalValue(Config config, String key, Type type) {
        if (isList(type)) {
            return config.getOptionalValues(key, wrappedType(type)).map(ArrayList::new);
        }
        if (isSet(type)) {
            return config.getOptionalValues(key, wrappedType(type)).map(LinkedHashSet::new);
        }
        return config.getOptionalValue(key, rawClass(type));
    }

    /**
     * {@link #optionalValue(Config, String, Type)} for an optional member of a {@code @ConfigProperties} class: a
     * missing property takes {@code defaultValue} when the member declares one. An empty default is no default, and a
     * present value that converts to nothing does not bring it back ({@code ConfigProperty#defaultValue}).
     */
    static Optional<?> optionalValue(Config config, String key, Type type, String defaultValue) {
        if (ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue) || defaultValue.isEmpty()
                || rawValuePresent(config, key)) {
            return optionalValue(config, key, type);
        }
        if (isList(type) || isSet(type)) {
            return Optional.ofNullable(convertCollection(config, wrappedType(type), isSet(type), defaultValue));
        }
        return config.getConverter(rawClass(type)).map(c -> c.convert(defaultValue));
    }

    /**
     * §5.3: distinguishes "property found but converter returns null" from
     * "property absent from all sources".
     */
    private static boolean rawValuePresent(Config config, String key) {
        ConfigValue cv = config.getConfigValue(key);
        if (cv == null) return false;
        String resolved = cv.getValue();
        if (resolved == null) return false;
        return !resolved.isEmpty();
    }

    /**
     * Synthetic {@link ConfigValue} for {@code @ConfigProperty ConfigValue}
     * injections when property is missing.
     */
    private record DefaultedConfigValue(String name, String value) implements ConfigValue {
        @Override public String getName() { return name; }
        @Override public String getValue() { return value; }
        @Override public String getRawValue() { return value; }
        @Override public String getSourceName() { return null; }
        @Override public int getSourceOrdinal() { return 0; }
    }

    private static Object convertDefault(Config config, Class<?> type, String defaultValue) {
        return config.getConverter(type)
                .orElseThrow(() -> new DeploymentException("No converter for type " + type.getName()))
                .convert(defaultValue);
    }

    private static boolean isOptional(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Optional.class;
    }

    private static boolean isProvider(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Provider.class;
    }

    private static boolean isSupplier(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Supplier.class;
    }

    private static boolean isList(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == List.class;
    }

    private static boolean isSet(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Set.class;
    }

    private static Collection<Object> resolveCollection(
            String key, Class<?> elementType, boolean asSet, String defaultValue) {
        Config config = ConfigProvider.getConfig();
        if (rawValuePresent(config, key)) {
            String raw = config.getConfigValue(key).getValue();
            Collection<Object> converted = convertCollection(config, elementType, asSet, raw);
            // §5.3, §5.4: a value of separators only converts to nothing, so the property is missing, as for an
            // array; ConfigProperty#defaultValue does not stand in for it.
            if (converted == null) {
                throw new DeploymentException("Cannot convert config property '" + key + "' to a collection of "
                        + elementType.getName() + " (converter returned null)");
            }
            return converted;
        }
        if (ConfigProperty.UNCONFIGURED_VALUE.equals(defaultValue)) {
            throw new DeploymentException("Missing required config property '" + key + "'");
        }
        Collection<Object> converted = convertCollection(config, elementType, asSet, defaultValue);
        if (converted == null) return asSet ? new LinkedHashSet<>() : new ArrayList<>();
        return converted;
    }

    /** {@code raw} as a list or a set of {@code elementType}; {@code null} when it converts to nothing. */
    private static Collection<Object> convertCollection(
            Config config, Class<?> elementType, boolean asSet, String raw) {
        // §5.4: comma split with backslash escaping, delegated through element
        // array conversion and then copied into the target collection.
        Object[] arr = (Object[]) config.getConverter(arrayClass(elementType))
                .orElseThrow(() -> new DeploymentException("No converter for " + elementType.getName() + "[]"))
                .convert(raw);
        if (arr == null) return null;
        Collection<Object> out = asSet ? LinkedHashSet.newLinkedHashSet(arr.length) : new ArrayList<>(arr.length);
        Collections.addAll(out, arr);
        return out;
    }

    private static Class<?> arrayClass(Class<?> componentType) {
        return java.lang.reflect.Array.newInstance(componentType, 0).getClass();
    }

    private static Class<?> wrappedType(Type type) {
        return rawClass(typeArgument(type));
    }

    private static Type typeArgument(Type type) {
        if (!(type instanceof ParameterizedType pt) || pt.getActualTypeArguments().length != 1) {
            throw new IllegalArgumentException("Expected single-parameterized type, got " + type.getTypeName());
        }
        return pt.getActualTypeArguments()[0];
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) {
            return c;
        }
        throw new IllegalArgumentException("Unsupported injection type: " + type.getTypeName());
    }

    private static String resolvePropertyName(ConfigProperty metadata, Member member) {
        String configured = metadata.name();
        if (configured != null
                && !configured.isBlank()
                && !ConfigProperty.UNCONFIGURED_VALUE.equals(configured)) {
            return configured;
        }
        // §6.1: default name is {@code <declaring-class-FQN>.<member-name>}.
        Class<?> declaring = member.getDeclaringClass();
        return declaring.getCanonicalName() + "." + member.getName();
    }
}


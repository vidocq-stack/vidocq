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
package io.vidocq.microprofile.ravel.cdi.internal;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.spi.InjectionPoint;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperties;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Creator for {@code @ConfigProperties} synthetic beans (MP Config 3.1 §6.4).
 *
 * <p>The effective prefix is resolved from current injection point:
 * field-level {@code @ConfigProperties} first, then class-level annotation,
 * otherwise empty prefix.</p>
 */
public class ConfigPropertiesSyntheticCreator implements SyntheticBeanCreator<Object> {

    /**
     * The factory Ravel's processor generated for a {@code @ConfigProperties} class, in the class's package: it
     * creates and fills the instance with plain code, so the class's package needs no {@code opens}. A class
     * compiled without the processor (another container, a library) keeps the reflective path below.
     */
    private static final ClassValue<java.util.Optional<io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties>> GENERATED =
            new ClassValue<>() {
                @Override
                protected java.util.Optional<io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties> computeValue(
                        Class<?> type) {
                    for (var factory : java.util.ServiceLoader.load(
                            io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties.class, type.getClassLoader())) {
                        if (factory.typeName().equals(type.getName())) {
                            return java.util.Optional.of(factory);
                        }
                    }
                    return java.util.Optional.empty();
                }
            };

    @Override
    public Object create(Instance<Object> lookup, Parameters params) {
        InjectionPoint ip = lookup.select(InjectionPoint.class).get();
        Class<?> beanClass = resolveBeanClass(ip.getType());
        String fieldPrefix = resolveFieldPrefix(ip);
        Config config = ConfigProvider.getConfig();

        var generated = GENERATED.get(beanClass);
        if (generated.isPresent()) {
            return createWith(generated.get(), fieldPrefix, config);
        }

        String resolvedPrefix = resolvePrefix(beanClass, fieldPrefix);
        Object instance = newInstance(beanClass);
        for (Field field : beanClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            populateField(instance, field, resolvedPrefix, config);
        }
        return instance;
    }

    private static Class<?> resolveBeanClass(java.lang.reflect.Type ipType) {
        if (ipType instanceof Class<?> c) return c;
        if (ipType instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) return c;
        throw new IllegalArgumentException("Unsupported @ConfigProperties type: " + ipType);
    }

    private static String resolveFieldPrefix(InjectionPoint ip) {
        // Case 1: standard CDI lookup (annotated field) exposes @ConfigProperties.
        var annotated = ip.getAnnotated();
        if (annotated != null) {
            ConfigProperties direct = annotated.getAnnotation(ConfigProperties.class);
            if (direct != null) {
                return direct.prefix();
            }
        }
        // Case 2: programmatic lookup via CDI.current().select(..., Literal.of(...)).
        // getAnnotated() may be null and annotation is passed as qualifier.
        for (var qualifier : ip.getQualifiers()) {
            if (qualifier instanceof ConfigProperties cp) {
                return cp.prefix();
            }
        }
        return ConfigProperties.UNCONFIGURED_PREFIX;
    }

    /** The instance the generated {@code factory} creates, under the effective prefix. */
    static Object createWith(io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties factory, String fieldPrefix,
                             Config config) {
        return factory.create(effectivePrefix(fieldPrefix, factory.classPrefix()), config);
    }

    /** The injection point's prefix, else the class's, else none (MP Config 3.1 §6.4). */
    static String effectivePrefix(String fieldPrefix, String classPrefix) {
        if (!ConfigProperties.UNCONFIGURED_PREFIX.equals(fieldPrefix)) {
            return fieldPrefix;
        }
        return ConfigProperties.UNCONFIGURED_PREFIX.equals(classPrefix) ? "" : classPrefix;
    }

    private static String resolvePrefix(Class<?> beanClass, String fieldPrefix) {
        if (!ConfigProperties.UNCONFIGURED_PREFIX.equals(fieldPrefix)) {
            return fieldPrefix;
        }
        ConfigProperties classAnno = beanClass.getAnnotation(ConfigProperties.class);
        if (classAnno != null && !ConfigProperties.UNCONFIGURED_PREFIX.equals(classAnno.prefix())) {
            return classAnno.prefix();
        }
        return "";
    }

    private static Object newInstance(Class<?> beanClass) {
        try {
            var ctor = beanClass.getDeclaredConstructor();
            ctor.setAccessible(true); // NOSONAR java:S3011 - a @ConfigProperties bean is a plain class of the application, built by reflection
            return ctor.newInstance();
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Cannot instantiate @ConfigProperties bean " + beanClass.getName(), e);
        }
    }

    private static void populateField(Object instance, Field field, String prefix, Config config) {
        ConfigProperty fieldAnno = field.getAnnotation(ConfigProperty.class);
        String propertyName = propertyName(field, fieldAnno, prefix);
        Class<?> rawType = field.getType();
        java.lang.reflect.Type genericType = field.getGenericType();

        Object value = lookupValue(config, propertyName, rawType, genericType, fieldAnno);
        if (value == null) return;

        try {
            field.setAccessible(true); // NOSONAR java:S3011 - the fields of a @ConfigProperties bean are set by reflection, whatever their visibility
            field.set(instance, value); // NOSONAR java:S3011 - same access, the write of the field opened above
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(
                    "Cannot set field " + field.getDeclaringClass().getName() + "." + field.getName(), e);
        }
    }

    private static String propertyName(Field field, ConfigProperty fieldAnno, String prefix) {
        if (fieldAnno != null
                && !ConfigProperty.UNCONFIGURED_VALUE.equals(fieldAnno.name())
                && !fieldAnno.name().isEmpty()) {
            return prefix.isEmpty() ? fieldAnno.name() : prefix + "." + fieldAnno.name();
        }
        return prefix.isEmpty() ? field.getName() : prefix + "." + field.getName();
    }

    private static Object lookupValue(Config config, String name, Class<?> rawType,
                                      java.lang.reflect.Type genericType, ConfigProperty fieldAnno) {
        String defaultValue = fieldAnno == null ? ConfigProperty.UNCONFIGURED_VALUE : fieldAnno.defaultValue();
        if (rawType == Optional.class) {
            return RavelConfigPropertyResolver.optionalValue(config, name, optionalArg(genericType), defaultValue);
        }
        if (rawType == OptionalInt.class) {
            return RavelConfigPropertyResolver.optionalValue(config, name, Integer.class, defaultValue)
                    .map(v -> (Object) OptionalInt.of((Integer) v))
                    .orElse(OptionalInt.empty());
        }
        if (rawType == OptionalLong.class) {
            return RavelConfigPropertyResolver.optionalValue(config, name, Long.class, defaultValue)
                    .map(v -> (Object) OptionalLong.of((Long) v))
                    .orElse(OptionalLong.empty());
        }
        if (rawType == OptionalDouble.class) {
            return RavelConfigPropertyResolver.optionalValue(config, name, Double.class, defaultValue)
                    .map(v -> (Object) OptionalDouble.of((Double) v))
                    .orElse(OptionalDouble.empty());
        }
        if (rawType == List.class || rawType == Set.class) {
            return RavelConfigPropertyResolver.optionalValue(config, name, genericType, defaultValue).orElse(null);
        }
        Optional<?> v = config.getOptionalValue(name, rawType);
        if (v.isPresent()) return v.get();
        if (fieldAnno != null && !ConfigProperty.UNCONFIGURED_VALUE.equals(fieldAnno.defaultValue())) {
            return config.getConverter(rawType)
                    .map(c -> (Object) c.convert(fieldAnno.defaultValue()))
                    .orElse(null);
        }
        return null;
    }

    /** The type argument of an {@code Optional} member; {@code String} for a raw one. */
    private static java.lang.reflect.Type optionalArg(java.lang.reflect.Type genericType) {
        if (genericType instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
            return pt.getActualTypeArguments()[0];
        }
        return String.class;
    }
}

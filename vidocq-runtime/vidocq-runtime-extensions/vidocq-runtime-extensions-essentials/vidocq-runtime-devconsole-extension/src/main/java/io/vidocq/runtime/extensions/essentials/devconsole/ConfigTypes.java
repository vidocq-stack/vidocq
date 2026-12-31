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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.runtime.config.keys.KeyCatalog;
import io.vidocq.runtime.config.keys.KeyDescription;
import io.vidocq.runtime.config.keys.KeyDescriptions;
import io.vidocq.runtime.config.keys.ValueProblem;
import io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo;
import io.vidocq.jakartaee.vauban.core.bean.model.QualifierInstance;
import io.vidocq.jakartaee.vauban.core.container.ManagedBean;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * What the {@code config} panel knows of the type of a key, and what it refuses before an override reloads the
 * application:
 *
 * <ul>
 *   <li>the key descriptions the jars ship, {@code META-INF/vidocq/config-user-keys.properties} and
 *       {@code config-keys.properties}, which describe the {@code vidocq.*} keys (read by
 *       {@code vidocq-runtime-config-keys});</li>
 *   <li>then the {@code @ConfigProperty} injection points of the application's beans, the key and the type the
 *       value converts to, as the container read them: what a jar writes wins.</li>
 * </ul>
 *
 * <p>A value is checked as {@link KeyCatalog#check} checks it, which converts as the runtime does: an {@code int},
 * a {@code long}, a {@code double}, a {@code boolean} ({@code true}, {@code yes}, {@code on}, {@code 1}, their
 * opposites), a {@code duration} as {@code java.time.Duration} parses it ({@code PT30S}), each item of a list, and
 * the allowed values. A Java type such as {@code java.net.URI} is the application's to convert, and is not checked;
 * nor is an expression, {@code ${...}}, which only the runtime expands.
 */
final class ConfigTypes {

    /** What the page writes in an empty duration field. */
    static final String DURATION_HINT = "a duration, such as PT30S, PT5M or PT1H30M";

    /** No description, no injection point: no key has a type. */
    static final ConfigTypes NONE = new ConfigTypes(KeyCatalog.of(List.of()));

    private static final System.Logger LOG = System.getLogger(DevConsoleExtension.LOGGER_NAME);

    private static final String CONFIG_PROPERTY = "org.eclipse.microprofile.config.inject.ConfigProperty";
    /** A key a description line can hold as it is: plain segments, no pattern, no quote. */
    private static final Pattern PLAIN_KEY = Pattern.compile("[A-Za-z0-9_-]++(?:\\.[A-Za-z0-9_-]++)*+");
    /** The prefix of a key of a profile, {@code %dev.}. */
    private static final Pattern PROFILE = Pattern.compile("%[^.]+\\.");
    private static final String TYPE = "type";
    /** The type names of the format, as a key description writes them. */
    private static final String STRING = "string";
    private static final String INT = "int";
    private static final String LONG = "long";
    private static final String DOUBLE = "double";
    private static final String BOOLEAN = "boolean";
    private static final String DURATION = "duration";
    /** The prefix of a list's type, {@code list:int}. */
    private static final String LIST = "list:";

    /** The type names of the format, by the Java type an injection point converts to. */
    private static final Map<String, String> SCALARS = Map.ofEntries(
            Map.entry("java.lang.String", STRING), Map.entry(INT, INT), Map.entry("java.lang.Integer", INT),
            Map.entry("java.util.OptionalInt", INT), Map.entry(LONG, LONG),
            Map.entry("java.lang.Long", LONG), Map.entry("java.util.OptionalLong", LONG),
            Map.entry(DOUBLE, DOUBLE), Map.entry("java.lang.Double", DOUBLE),
            Map.entry("java.util.OptionalDouble", DOUBLE), Map.entry("float", DOUBLE),
            Map.entry("java.lang.Float", DOUBLE), Map.entry(BOOLEAN, BOOLEAN),
            Map.entry("java.lang.Boolean", BOOLEAN), Map.entry("java.time.Duration", DURATION));
    /** The wrappers whose value is the value of their type argument. */
    private static final List<String> WRAPPERS = List.of("java.util.Optional", "java.util.function.Supplier",
            "jakarta.inject.Provider", "jakarta.enterprise.inject.Instance");
    /** The collections a value of several items, separated by commas, converts to. */
    private static final List<String> COLLECTIONS = List.of("java.util.List", "java.util.Set",
            "java.util.Collection", "java.util.SortedSet");

    private final KeyCatalog catalog;

    private ConfigTypes(KeyCatalog catalog) {
        this.catalog = catalog;
    }

    /**
     * The types {@code reading} gives, or {@link #NONE} when it fails: a failure costs the panel its types only. The
     * log names the failure's class alone, its message may quote a configured value.
     */
    static ConfigTypes orNone(Supplier<ConfigTypes> reading) {
        try {
            return reading.get();
        } catch (RuntimeException | LinkageError failed) {
            LOG.log(System.Logger.Level.DEBUG, "Dev console panel 'config' could not read the types of the keys: "
                    + failed.getClass().getName());
            return NONE;
        }
    }

    /**
     * The types of these descriptions, then of these injection points.
     *
     * @param jars     what the jars describe, in order
     * @param injected the type name of each key an injection point reads, in the format's words
     *                 ({@link #injected})
     */
    static ConfigTypes of(List<KeyCatalog.Jar> jars, Map<String, String> injected) {
        StringBuilder text = new StringBuilder("format=1\n");
        new TreeMap<>(injected).forEach((key, type) -> {
            if (PLAIN_KEY.matcher(key).matches()) {
                text.append(key).append('|').append(TYPE).append('=').append(type).append('\n');
            }
        });
        List<KeyCatalog.Jar> all = new ArrayList<>(jars);
        all.add(new KeyCatalog.Jar(KeyDescriptions.none(), KeyDescriptions.read("injection points", text.toString())));
        return new ConfigTypes(KeyCatalog.of(all));
    }

    /**
     * The types of the descriptions {@code loader} finds, then of these injection points. A file that cannot be read
     * is skipped: the keys it describes have no type.
     *
     * @param loader   the application's loader, which sees the jars of the boot layer too; {@code null} for none
     * @param injected the type name of each key an injection point reads
     */
    static ConfigTypes read(ClassLoader loader, Map<String, String> injected) {
        List<KeyCatalog.Jar> jars = new ArrayList<>();
        if (loader != null) {
            for (URL url : resources(loader, KeyCatalog.WRITTEN)) {
                jars.add(new KeyCatalog.Jar(descriptions(url), KeyDescriptions.none()));
            }
            for (URL url : resources(loader, KeyCatalog.GENERATED)) {
                jars.add(new KeyCatalog.Jar(KeyDescriptions.none(), descriptions(url)));
            }
        }
        return of(jars, injected);
    }

    private static List<URL> resources(ClassLoader loader, String name) {
        try {
            return Collections.list(loader.getResources(name));
        } catch (IOException _) {
            return List.of();
        }
    }

    private static KeyDescriptions descriptions(URL url) {
        try {
            URLConnection connection = url.openConnection();
            // A cached connection keeps the jar open after a dev reload.
            connection.setUseCaches(false);
            try (InputStream in = connection.getInputStream()) {
                return KeyDescriptions.read(url.toString(), in);
            }
        } catch (IOException _) {
            return KeyDescriptions.none();
        }
    }

    /**
     * The keys the {@code @ConfigProperty} injection points of the beans of {@code container} read, as
     * {@link #injected(Iterable)} gives them; none without a container.
     *
     * @param container the running container, or {@code null}
     */
    static Map<String, String> injected(VaubanContainer container) {
        if (container == null) {
            return Map.of();
        }
        List<InjectionPointInfo> points = new ArrayList<>();
        for (Bean<?> bean : container.getBeanManager().getBeans(Object.class, Any.Literal.INSTANCE)) {
            if (bean instanceof ManagedBean<?> managed) {
                points.addAll(managed.descriptor().injectionPoints());
            }
        }
        return injected(points);
    }

    /**
     * The keys the {@code @ConfigProperty} injection points read, each with the type its value converts to in the
     * words of the format: {@code int}, {@code list:string}, {@code java.net.URI}. An {@code Optional}, a
     * {@code Provider} or a {@code Supplier} reads the type it holds. A point without a {@code name} is left out:
     * MicroProfile Config then derives the key from the class and the member. A type the format has no word for,
     * {@code char} or a type variable, is left out too; of two points of a key, the first is kept.
     *
     * @param points injection points of the application's beans
     */
    static Map<String, String> injected(Iterable<InjectionPointInfo> points) {
        Map<String, String> types = new TreeMap<>();
        for (InjectionPointInfo point : points) {
            for (QualifierInstance qualifier : point.declaredQualifiers()) {
                if (CONFIG_PROPERTY.equals(qualifier.annotationName().value())
                        && qualifier.members().get("name") instanceof AnnotationValue.StringVal(String key)
                        && !key.isEmpty()) {
                    typeName(point.requiredType(), true).ifPresent(type -> types.putIfAbsent(key, type));
                }
            }
        }
        return types;
    }

    /** The format's word for {@code type}; a list only when {@code listAllowed}. */
    private static Optional<String> typeName(TypeInfo type, boolean listAllowed) {
        return switch (type) {
            case TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind kind) ->
                    Optional.ofNullable(SCALARS.get(kind.name().toLowerCase(Locale.ROOT)));
            case TypeInfo.ClassType(var name) -> Optional.of(SCALARS.getOrDefault(name.value(), name.value()));
            case TypeInfo.ArrayType(TypeInfo component, int dimensions) when listAllowed && dimensions == 1 ->
                    typeName(component, false).map(item -> LIST + item);
            case TypeInfo.ParameterizedType(var raw, var arguments, _) when arguments.size() == 1 -> {
                if (WRAPPERS.contains(raw.value())) {
                    yield typeName(arguments.getFirst(), listAllowed);
                }
                yield listAllowed && COLLECTIONS.contains(raw.value())
                        ? typeName(arguments.getFirst(), false).map(item -> LIST + item)
                        : Optional.empty();
            }
            default -> Optional.empty();
        };
    }

    /** The description of {@code key}, read as its plain key when it is a profile's. */
    private Optional<KeyDescription> describe(String key) {
        return catalog.describe(plain(key));
    }

    private static String plain(String key) {
        var profile = PROFILE.matcher(key);
        return profile.lookingAt() ? key.substring(profile.end()) : key;
    }

    /**
     * The type of {@code key} as the table shows it: {@code int}, {@code string (SEVERE, WARNING, INFO)} with its
     * allowed values; {@code ""} when nothing describes it.
     */
    String type(String key) {
        return describe(key).map(description -> description.values().isEmpty() ? description.type()
                : description.type() + " (" + String.join(", ", description.values()) + ")").orElse("");
    }

    /** As {@link #refusal(String, String, boolean)} for a key that names no secret. */
    Optional<String> refusal(String key, String value) {
        return refusal(key, value, false);
    }

    /**
     * Why {@code value} cannot be the value of {@code key}: empty, or with white space around it, for a key of a type
     * other than a plain {@code string}; then the type, then the allowed values; a deprecated key is no reason. Empty
     * when it can, or when nothing describes the key.
     *
     * <p>The key descriptions take an empty value as no value and strip a value before they check it, but the
     * runtime does neither: MicroProfile Config reads an empty value as a missing one, and neither the native
     * converters nor Ravel's trim, so {@code " 8080"} fails the boot. A plain string takes both as text, and a key
     * nothing describes takes anything: an empty value is how a property clears an optional key.
     *
     * @param secret whether the key names a secret: a list's refusal then names no item of the value
     * @return what is wrong, to be read after the value: {@code is not an int}
     */
    Optional<String> refusal(String key, String value, boolean secret) {
        Optional<KeyDescription> described = describe(key);
        if (described.isEmpty()) {
            return Optional.empty();
        }
        KeyDescription description = described.get();
        String text = value == null ? "" : value;
        boolean plainString = STRING.equals(description.type()) && description.values().isEmpty();
        if (!plainString && text.isEmpty()) {
            return Optional.of("is empty: the key takes a value of type " + type(key));
        }
        if (!plainString && !text.equals(text.strip())) {
            return Optional.of("has white space around it: the key takes a value of type " + type(key)
                    + " without it");
        }
        Optional<String> problem = catalog.check(plain(key), text).stream()
                .filter(found -> found.kind() != ValueProblem.Kind.DEPRECATED).map(ValueProblem::message).findFirst();
        return secret && description.type().startsWith(LIST)
                ? problem.map(_ -> "is not of type " + type(key)) : problem;
    }

    /**
     * The shape of the page's value field for {@code key}, as a JSON object: {@code {"type":"boolean"}}, an
     * {@code integer} or a {@code number}, {@code {"enum":[...]}} for allowed values, a {@code string} with a
     * {@code description} for a duration; {@code ""} for a text field.
     */
    String shape(String key) {
        JsonWriter out = new JsonWriter();
        return writeShape(key, out) ? out.toString() : "";
    }

    /** Whether the value field of {@code key} has a {@linkplain #shape shape}. */
    boolean hasShape(String key) {
        return describe(key).map(description -> !description.values().isEmpty() || jsonType(description) != null)
                .orElse(false);
    }

    /**
     * Writes the {@linkplain #shape shape} of {@code key} as the next value of {@code out}.
     *
     * @return {@code false}, and nothing written, when it has none
     */
    boolean writeShape(String key, JsonWriter out) {
        if (!hasShape(key)) {
            return false;
        }
        KeyDescription description = describe(key).orElseThrow();
        out.beginObject();
        if (!description.values().isEmpty()) {
            out.name("enum").beginArray();
            description.values().forEach(out::value);
            out.endArray();
        } else {
            String type = jsonType(description);
            out.name(TYPE).value(type);
            if (DURATION.equals(description.type())) {
                out.name("description").value(DURATION_HINT);
            }
        }
        out.endObject();
        return true;
    }

    /** The JSON Schema type of the field of a key of this description; {@code null} for a text field. */
    private static String jsonType(KeyDescription description) {
        return switch (description.type()) {
            case BOOLEAN -> BOOLEAN;
            case INT, LONG -> "integer";
            case DOUBLE -> "number";
            case DURATION -> STRING;
            default -> null;
        };
    }
}

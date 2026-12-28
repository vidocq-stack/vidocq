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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import javax.annotation.processing.Messager;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Reads the {@code @DataSourceDefinition}s of the compiled classes (Jakarta Annotations 3.0) through their mirrors:
 * the processor depends on no API jar. What it cannot apply is a warning here, where its author reads it. No message
 * quotes a value: it may be a password.
 */
final class DefinitionReader {

    private static final String DEFINITION = "jakarta.annotation.sql.DataSourceDefinition";
    private static final String DEFINITIONS = "jakarta.annotation.sql.DataSourceDefinitions";

    /** How a message names an annotation: its name follows. */
    private static final String WRITTEN = "@DataSourceDefinition ";

    private static final String PASSWORD = "password";
    /** {@code ;password=x}, {@code ?password=x}, {@code //user:x@host}, or Oracle's {@code thin:user/x@host}. */
    private static final Pattern PASSWORD_IN_URL =
            Pattern.compile("(?i)[;?&]password=|//[^/@:]*:[^/@]*@|thin:[^/@]+/[^@]+@");

    private static final String JAVA = "java:";
    private static final String ENVIRONMENT = "java:comp/env/";
    /** Where a name may be; what follows is the name of the pool. */
    private static final List<String> NAMESPACES = List.of(ENVIRONMENT, "java:module/", "java:app/", "java:global/");

    private static final Set<String> TEXTS = Set.of("url", "user", PASSWORD);
    private static final Set<String> NUMBERS = Set.of("minPoolSize", "maxPoolSize", "maxIdleTime");
    /** Read apart, or of no use: the driver comes from the URL. */
    private static final Set<String> SILENT = Set.of("name", "className", "description", "properties");

    private final Elements elements;
    private final Messager messager;

    DefinitionReader(Elements elements, Messager messager) {
        this.elements = elements;
        this.messager = messager;
    }

    /**
     * A definition as the pool extension reads it.
     *
     * @param name       its absolute name, such as {@code java:app/jdbc/orders}
     * @param pool       the name of its pool, {@code jdbc/orders}
     * @param values     what the source sets among the URL, the user, the password and the sizes, by member name
     * @param properties its driver properties
     * @param origin     the class that carries it
     * @param id         that class and the number of the definition on it, such as {@code app/Orders#1}: its key,
     *                   without a dot, which no definition of another compilation has
     */
    record Definition(String name, String pool, Map<String, String> values, Map<String, String> properties,
                      Element origin, String id) {

        /** Whether a component of another namespace than {@code java:comp/env} looks it up. */
        boolean needsLink() {
            return !name.startsWith(ENVIRONMENT);
        }

        /** Whether the source writes a password: the member, a driver property or a part of the URL. */
        boolean hasPassword() {
            return values.containsKey(PASSWORD) || properties.keySet().stream().anyMatch(PASSWORD::equalsIgnoreCase)
                    || PASSWORD_IN_URL.matcher(values.getOrDefault("url", "")).find();
        }

        String poolName() {
            return ENVIRONMENT + pool;
        }

        /** Without the values, a password maybe among them. */
        @Override
        public String toString() {
            return "Definition[" + name + "]";
        }
    }

    /** The definitions of the round, by pool name; one that has no name for a pool, or another's, is an error. */
    Collection<Definition> read(RoundEnvironment round) {
        Map<String, Definition> byPool = new TreeMap<>();
        for (Element type : annotated(round)) {
            int number = 0;
            for (AnnotationMirror mirror : definitions(type)) {
                Definition definition = definition(mirror, type, type.toString().replace('.', '/') + "#" + ++number);
                if (definition != null) {
                    Definition other = byPool.putIfAbsent(definition.pool(), definition);
                    if (other != null) {
                        messager.printMessage(Diagnostic.Kind.ERROR, WRITTEN + definition.name()
                                + " and " + other.name() + " are both the pool " + definition.pool()
                                + ": rename one of them", type);
                    }
                }
            }
        }
        return byPool.values().stream().sorted(Comparator.comparing(Definition::name)).toList();
    }

    /** The annotated classes, in name order: the resource is the same whatever order javac gives them in. */
    private List<Element> annotated(RoundEnvironment round) {
        Map<String, Element> types = new TreeMap<>();
        for (String annotation : List.of(DEFINITION, DEFINITIONS)) {
            TypeElement type = elements.getTypeElement(annotation);
            if (type != null) {
                round.getElementsAnnotatedWith(type).forEach(found -> types.put(found.toString(), found));
            }
        }
        return List.copyOf(types.values());
    }

    private static List<AnnotationMirror> definitions(Element type) {
        List<AnnotationMirror> found = new ArrayList<>();
        for (AnnotationMirror mirror : type.getAnnotationMirrors()) {
            String annotation = mirror.getAnnotationType().toString();
            if (annotation.equals(DEFINITION)) {
                found.add(mirror);
            } else if (annotation.equals(DEFINITIONS)) {
                list(written(mirror).get("value")).stream().map(AnnotationValue::getValue)
                        .map(AnnotationMirror.class::cast).forEach(found::add);
            }
        }
        return found;
    }

    private Definition definition(AnnotationMirror mirror, Element type, String id) {
        Map<String, AnnotationValue> written = written(mirror);
        String declared = text(written.get("name"));
        String name = absolute(declared);
        String pool = pool(name);
        if (pool.isBlank()) {
            messager.printMessage(Diagnostic.Kind.ERROR, "@DataSourceDefinition '" + declared + "' names no data source:"
                    + " a name is relative to java:comp/env, such as jdbc/orders, or starts with java:comp/env/,"
                    + " java:module/, java:app/ or java:global/, such as java:app/jdbc/orders", type);
            return null;
        }
        Map<String, String> values = new TreeMap<>();
        Set<String> ignored = new TreeSet<>();
        written.forEach((member, value) -> {
            String text = text(value);
            if (TEXTS.contains(member) ? !text.isEmpty() : NUMBERS.contains(member) && !text.equals("-1")) {
                values.put(member, text);
            } else if (!TEXTS.contains(member) && !NUMBERS.contains(member) && !SILENT.contains(member)) {
                ignored.add(member);
            }
        });
        Definition definition = new Definition(name, pool, values, properties(written.get("properties")), type, id);
        warn(definition, ignored);
        return definition;
    }

    /** A name as a lookup writes it: relative to {@code java:comp/env} unless it starts with {@code java:}. */
    static String absolute(String declared) {
        return declared.startsWith(JAVA) ? declared : ENVIRONMENT + declared;
    }

    /**
     * The name of the pool of a data source, empty when its name is in none of the four namespaces or ends with a
     * slash, which no lookup has.
     */
    static String pool(String absolute) {
        return NAMESPACES.stream().filter(space -> absolute.startsWith(space) && !absolute.endsWith("/")).map(space -> absolute.substring(space.length()))
                .findFirst().orElse("");
    }

    private void warn(Definition definition, Set<String> ignored) {
        String name = definition.name();
        Element type = definition.origin();
        String key = "vidocq.pool." + definition.pool();
        if (!ignored.isEmpty()) {
            messager.printMessage(Diagnostic.Kind.WARNING, WRITTEN + name + ": the pool does not apply "
                    + String.join(", ", ignored), type);
        }
        if (!definition.values().containsKey("url")) {
            messager.printMessage(Diagnostic.Kind.WARNING, WRITTEN + name + " has no url: no pool opens"
                    + " unless the configuration sets " + key + ".url", type);
        }
        if (definition.hasPassword()) {
            messager.printMessage(Diagnostic.Kind.WARNING, WRITTEN + name + " has a password, which"
                    + " the packaged application holds in clear: set " + key + ".password in the configuration instead",
                    type);
        }
    }

    /** {@code "name=value"} each; one without a value is an empty one. */
    private static Map<String, String> properties(AnnotationValue value) {
        Map<String, String> properties = new TreeMap<>();
        for (AnnotationValue each : list(value)) {
            String property = text(each);
            int equal = property.indexOf('=');
            String key = (equal < 0 ? property : property.substring(0, equal)).strip();
            if (!key.isEmpty()) {
                properties.put(key, equal < 0 ? "" : property.substring(equal + 1));
            }
        }
        return properties;
    }

    /** The members the source sets, by name; the defaults of the annotation are left out. */
    private static Map<String, AnnotationValue> written(AnnotationMirror mirror) {
        Map<String, AnnotationValue> members = new TreeMap<>();
        mirror.getElementValues().forEach((member, value) -> members.put(member.getSimpleName().toString(), value));
        return members;
    }

    private static List<? extends AnnotationValue> list(AnnotationValue value) {
        return value != null && value.getValue() instanceof List<?> values
                ? values.stream().map(AnnotationValue.class::cast).toList() : List.of();
    }

    private static String text(AnnotationValue value) {
        return value == null ? "" : String.valueOf(value.getValue());
    }
}

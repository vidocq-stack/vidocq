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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml;

import io.vidocq.foy.internal.boot.ApplicationSources;
import io.vidocq.foy.internal.webxml.EnvironmentElement;
import io.vidocq.foy.internal.webxml.EnvironmentElement.Child;
import io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.PoolDeclarations;
import jakarta.servlet.ServletException;
import org.xml.sax.SAXParseException;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The {@code <data-source>}s of {@code web.xml} and of the web fragments, as pools of Mansart. No message quotes a
 * value: it may be a password.
 *
 * <p>{@code VidocqDataSourcesProcessor} knows this class by its name: it generates the beans of these pools only when
 * the compilation sees it.
 */
public final class WebXmlPools implements PoolDeclarations {

    private static final System.Logger LOG = System.getLogger(WebXmlPools.class.getName());

    private static final String ELEMENT = "data-source";
    private static final String ORIGIN = "<" + ELEMENT + ">";
    private static final String ENVIRONMENT = "java:comp/env/";
    /** Where a name may be; what follows is the name of the pool. */
    private static final List<String> NAMESPACES = List.of(ENVIRONMENT, "java:module/", "java:app/", "java:global/");

    private static final String URL = "url";
    private static final String PASSWORD = "password";
    private static final Map<String, String> TEXTS = Map.of(URL, URL, "user", "user", PASSWORD, PASSWORD);
    /** The sizes and the time, by element, under the names {@code @DataSourceDefinition} gives them. */
    private static final Map<String, String> NUMBERS = Map.of("min-pool-size", "minPoolSize", "max-pool-size",
            "maxPoolSize", "max-idle-time", "maxIdleTime");
    /** Read apart, or of no use: the driver comes from the URL. */
    private static final Set<String> SILENT = Set.of("name", "class-name", "description", "property");
    /** {@code ;password=x}, {@code ?password=x}, {@code //user:x@host}, or Oracle's {@code thin:user/x@host}. */
    private static final Pattern PASSWORD_IN_URL =
            Pattern.compile("(?i)[;?&]password=|//[^/@:]*:[^/@]*@|thin:[^/@]+/[^@]+@");

    private final Consumer<String> warnings;

    /** For the pool extension, which finds it through {@code ServiceLoader}. */
    public WebXmlPools() {
        this(warning -> LOG.log(System.Logger.Level.WARNING, warning));
    }

    WebXmlPools(Consumer<String> warnings) {
        this.warnings = warnings;
    }

    @Override
    public List<Declaration> declared(ClassLoader application) {
        if (application == null) {
            return List.of();
        }
        try {
            return ApplicationSources.environment(application).stream()
                    .filter(element -> element.element().equals(ELEMENT)).map(this::declaration).toList();
        } catch (ServletException unreadable) {
            // Without the cause: the message of the parser may quote a part of a password.
            throw new IllegalStateException("The <data-source>s of the web descriptors cannot be read: "
                    + unreadable.getMessage() + line(unreadable));
        }
    }

    private static String line(Throwable unreadable) {
        for (Throwable cause = unreadable; cause != null; cause = cause.getCause()) {
            if (cause instanceof SAXParseException at) {
                return " (line " + at.getLineNumber() + ")";
            }
        }
        return "";
    }

    private Declaration declaration(EnvironmentElement element) {
        String name = element.name().startsWith("java:") ? element.name() : ENVIRONMENT + element.name();
        String pool = NAMESPACES.stream().filter(space -> name.startsWith(space) && !name.endsWith("/")).map(space -> name.substring(space.length()))
                .findFirst().orElse("");
        if (pool.isBlank()) {
            throw new IllegalStateException(written(name) + " names no data source: a name is relative to"
                    + " java:comp/env, such as jdbc/orders, or starts with java:comp/env/, java:module/, java:app/ or"
                    + " java:global/, such as java:app/jdbc/orders");
        }
        Map<String, String> values = new HashMap<>();
        Set<String> ignored = new TreeSet<>();
        for (Child child : element.children()) {
            if (TEXTS.containsKey(child.name())) {
                put(values, TEXTS.get(child.name()), child.text());
            } else if (NUMBERS.containsKey(child.name())) {
                put(values, NUMBERS.get(child.name()), number(child, name));
            } else if (!SILENT.contains(child.name())) {
                ignored.add(child.name());
            }
        }
        Map<String, String> properties = properties(element);
        if (!ignored.isEmpty()) {
            warnings.accept(written(name) + ": the pool does not apply " + String.join(", ", ignored));
        }
        if (values.containsKey(PASSWORD) || properties.keySet().stream().anyMatch(PASSWORD::equalsIgnoreCase)
                || PASSWORD_IN_URL.matcher(values.getOrDefault(URL, "")).find()) {
            warnings.accept(written(name) + " has a password, which the packaged application holds in clear: set"
                    + " vidocq.pool." + pool + "." + PASSWORD + " in the configuration instead");
        }
        return new Declaration(ORIGIN, name, values, properties);
    }

    private static void put(Map<String, String> values, String key, String value) {
        if (!value.isEmpty()) {
            values.put(key, value);
        }
    }

    /** The text of a size or of a time, checked here: the pool extension does not know the element. */
    private static String number(Child child, String name) {
        String text = child.text();
        try {
            return text.isEmpty() ? text : String.valueOf(Integer.parseInt(text));
        } catch (NumberFormatException _) {
            throw new IllegalStateException(written(name) + " has a <" + child.name() + "> that is no number");
        }
    }

    /** The {@code <property>}s; one without a value is an empty one. */
    private static Map<String, String> properties(EnvironmentElement element) {
        Map<String, String> properties = new LinkedHashMap<>();
        for (Child property : element.children()) {
            if (property.name().equals("property")) {
                String key = text(property, "name");
                if (!key.isEmpty()) {
                    properties.put(key, text(property, "value"));
                }
            }
        }
        return properties;
    }

    private static String text(Child parent, String name) {
        return parent.children().stream().filter(child -> child.name().equals(name)).map(Child::text).findFirst()
                .orElse("");
    }

    private static String written(String name) {
        return "The " + ORIGIN + " " + name + " of the web descriptors";
    }
}

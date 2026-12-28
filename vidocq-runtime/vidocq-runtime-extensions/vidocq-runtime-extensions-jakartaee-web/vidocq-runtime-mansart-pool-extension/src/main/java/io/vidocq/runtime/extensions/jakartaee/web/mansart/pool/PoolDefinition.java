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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * A data source the application itself declares, in the terms of the pool.
 *
 * @param origin           what declares it, such as {@code @DataSourceDefinition} or {@code <data-source>}
 * @param name             its JNDI name, such as {@code java:app/jdbc/orders}
 * @param settings         what it sets, by the key a pool has after {@code vidocq.pool.<name>.}, such as {@code url}
 * @param driverProperties the properties of its driver
 */
record PoolDefinition(String origin, String name, Map<String, String> settings,
                      Map<String, String> driverProperties) {

    /** The origin of a definition the build listed. */
    static final String ANNOTATION = "@DataSourceDefinition";

    private static final List<String> NAMESPACES =
            List.of("java:comp/env/", "java:module/", "java:app/", "java:global/");
    private static final String PASSWORD = "password";
    private static final String MAX_SIZE = "maxSize";
    private static final int DEFAULT_MAX_SIZE = 10;
    private static final Duration DEFAULT_MAX_LIFETIME = Duration.ofMinutes(30);

    PoolDefinition {
        settings = Map.copyOf(settings);
        driverProperties = Map.copyOf(driverProperties);
    }

    /**
     * The definition whose members have {@code values}, by the names Jakarta Annotations gives them, such as
     * {@code maxPoolSize}. A size or a time that means nothing is left to the pool, and a default of the pool the
     * definition contradicts gives way: a server accepts a minimum of 20 connections without a maximum.
     *
     * <p>A user or a password among the driver properties is the one of the pool, unless the member sets it: the driver
     * reads its properties last, and would prefer it to the configured one.
     */
    static PoolDefinition of(String origin, String name, Map<String, String> values,
                             Map<String, String> driverProperties) {
        Map<String, String> settings = new HashMap<>();
        Map<String, String> properties = new HashMap<>(driverProperties);
        move(properties, "user", settings, "username");
        move(properties, PASSWORD, settings, PASSWORD);
        copy(values, "url", settings, "url");
        copy(values, "user", settings, "username");
        copy(values, PASSWORD, settings, PASSWORD);
        int minimum = positive(values, "minPoolSize");
        int maximum = positive(values, "maxPoolSize");
        int idleSeconds = positive(values, "maxIdleTime");
        if (minimum > 0) {
            settings.put("minIdle", String.valueOf(minimum));
        }
        if (maximum > 0) {
            settings.put(MAX_SIZE, String.valueOf(maximum));
        } else if (minimum > DEFAULT_MAX_SIZE) {
            settings.put(MAX_SIZE, String.valueOf(minimum));
        }
        if (idleSeconds > 0) {
            Duration idle = Duration.ofSeconds(idleSeconds);
            settings.put("idleTimeout", idle.toString());
            if (idle.compareTo(DEFAULT_MAX_LIFETIME) > 0) {
                settings.put("maxLifetime", idle.toString());
            }
        }
        return new PoolDefinition(origin, name, settings, properties);
    }

    private static void copy(Map<String, String> values, String member, Map<String, String> settings, String key) {
        String value = values.get(member);
        if (value != null) {
            settings.put(key, value);
        }
    }

    private static void move(Map<String, String> properties, String property, Map<String, String> settings,
                             String key) {
        String value = properties.remove(property);
        if (value != null) {
            settings.put(key, value);
        }
    }

    /**
     * What the pool is set to: the {@code configured} keys, then those of the definition. A bound of the definition
     * that contradicts the other bound, configured, follows it: {@code maxSize=5} makes a minimum of 20 a minimum of 5.
     */
    Function<String, Optional<String>> under(Function<String, Optional<String>> configured) {
        Map<String, String> own = new HashMap<>(settings);
        bound(own, configured, "minIdle", MAX_SIZE, Integer::valueOf);
        bound(own, configured, "idleTimeout", "maxLifetime", Duration::parse);
        return key -> configured.apply(key).or(() -> Optional.ofNullable(own.get(key)));
    }

    private static <T extends Comparable<T>> void bound(Map<String, String> own,
            Function<String, Optional<String>> configured, String low, String high, Function<String, T> parsed) {
        configured.apply(high).map(parsed).ifPresent(limit -> own.computeIfPresent(low,
                (_, value) -> parsed.apply(value).compareTo(limit) > 0 ? limit.toString() : value));
        configured.apply(low).map(parsed).ifPresent(limit -> own.computeIfPresent(high,
                (_, value) -> parsed.apply(value).compareTo(limit) < 0 ? limit.toString() : value));
    }

    private static int positive(Map<String, String> values, String member) {
        return Math.max(0, Integer.parseInt(values.getOrDefault(member, "0")));
    }

    /** The name of its pool: its JNDI name without the namespace, such as {@code jdbc/orders}. */
    String pool() {
        return NAMESPACES.stream().filter(name::startsWith).findFirst()
                .map(namespace -> name.substring(namespace.length())).orElse(name);
    }

    /** What declares it and its name, as a message says it. */
    String written() {
        return origin + " " + name;
    }

    /** The name and what is set, never a value: a password, or one in the URL or in a driver property. */
    @Override
    public String toString() {
        return "PoolDefinition[" + written() + ", " + settings.keySet().stream().sorted().toList() + ", "
                + driverProperties.keySet().stream().sorted().toList() + "]";
    }
}

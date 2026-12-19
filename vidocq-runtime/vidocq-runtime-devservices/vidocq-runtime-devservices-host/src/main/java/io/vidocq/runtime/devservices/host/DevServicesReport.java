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
package io.vidocq.runtime.devservices.host;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Renders the JDBC connection coordinates published by the dev services into a human-readable console
 * block and a machine-readable {@code vidocq-dev-services.properties} file, so any external tool — a SQL
 * client, a migration runner, a shell script — can reach the dev databases without guessing a random
 * port.
 *
 * <p>Provider-agnostic: it groups the collected {@code vidocq.pool[.<name>].url|username|password} keys
 * by datasource ({@code default} for the {@code @Default} pool, then each named one) and derives host and
 * port from the JDBC URL. Pure functions — the host owns the logging and the file IO.</p>
 */
public final class DevServicesReport {

    private static final String POOL_PREFIX = "vidocq.pool.";
    /** A service's own coordinates, {@code vidocq.dev.<service>.<field>}, listed as {@code <service>.<field>}. */
    private static final String DEV_PREFIX = "vidocq.dev.";
    private static final String URL = "url";
    private static final String USERNAME = "username";
    private static final String PASSWORD = "password";

    /** First line of the console block — deliberately tool-neutral (not "DataGrip", not "psql"). */
    public static final String CONSOLE_HEADER = "Connection information:";

    /** What the console block shows for a service's secret, whose value only the file holds. */
    static final String SECRET_IN_FILE = "configured, in the file written below";

    private DevServicesReport() {
    }

    /** A single datasource's reachable coordinates; {@code host}/{@code port} are {@code null} when not parseable. */
    public record Coordinates(String name, String url, String host, String port, String username, String password) {
    }

    /**
     * Groups collected props by datasource. {@code default} (from {@code vidocq.pool.url|username|password})
     * comes first, then named datasources ({@code vidocq.pool.<name>.…}) in alphabetical order. A datasource
     * with no {@code url} is dropped — there is nothing to connect to.
     */
    public static List<Coordinates> datasources(Map<String, String> collected) {
        Map<String, String> dflt = new LinkedHashMap<>();
        TreeMap<String, Map<String, String>> named = new TreeMap<>();
        for (Map.Entry<String, String> e : collected.entrySet()) {
            String key = e.getKey();
            if (key.startsWith(POOL_PREFIX)) {
                collect(key.substring(POOL_PREFIX.length()), e.getValue(), dflt, named);
            }
        }
        List<Coordinates> out = new ArrayList<>();
        if (dflt.get(URL) != null) {
            out.add(coordinatesOf("default", dflt));
        }
        for (Map.Entry<String, Map<String, String>> e : named.entrySet()) {
            if (e.getValue().get(URL) != null) {
                out.add(coordinatesOf(e.getKey(), e.getValue()));
            }
        }
        return out;
    }

    /**
     * Files the pool key {@code rest} (what follows {@code vidocq.pool.}) under the default datasource or a named
     * one, when it is a coordinate.
     */
    private static void collect(String rest, String value, Map<String, String> dflt,
                                Map<String, Map<String, String>> named) {
        int dot = rest.lastIndexOf('.');
        if (dot < 0) {
            if (isField(rest)) {
                dflt.put(rest, value);
            }
            return;
        }
        String name = rest.substring(0, dot);
        String field = rest.substring(dot + 1);
        // a nested name or a tuning key (maxSize, validation, …) is not a coordinate
        if (name.indexOf('.') < 0 && isField(field)) {
            named.computeIfAbsent(name, k -> new LinkedHashMap<>()).put(field, value);
        }
    }

    /** The console block lines (empty when no datasource was provisioned). The host logs each one. */
    public static List<String> consoleLines(Map<String, String> collected) {
        List<Coordinates> ds = datasources(collected);
        Map<String, String> services = serviceCoordinates(collected);
        if (ds.isEmpty() && services.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        lines.add(CONSOLE_HEADER);
        // A service's secret, such as the Keycloak administrator's password, stays in the file alone: a log is kept,
        // and shared, far more often than target/ is.
        services.forEach((key, value) -> lines.add("  " + key + " : "
                + (SecretMasking.isSecret(key) ? SECRET_IN_FILE : value)));
        for (Coordinates c : ds) {
            lines.add("  Datasource: " + c.name());
            lines.add("    JDBC URL : " + c.url());
            if (c.host() != null) {
                lines.add("    Host     : " + c.host());
            }
            if (c.port() != null) {
                lines.add("    Port     : " + c.port());
            }
            if (c.username() != null) {
                lines.add("    Username : " + c.username());
            }
            if (c.password() != null) {
                lines.add("    Password : " + c.password());
            }
        }
        return lines;
    }

    /** The {@code vidocq-dev-services.properties} body: {@code datasource.<name>.{url,host,port,username,password}}. */
    public static String fileContent(Map<String, String> collected) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Vidocq dev services — connection information (generated; do not edit).\n");
        sb.append("# Rewritten on each `vidocq:dev` start.\n");
        for (Coordinates c : datasources(collected)) {
            String p = "datasource." + c.name() + ".";
            append(sb, p, URL, c.url());
            append(sb, p, "host", c.host());
            append(sb, p, "port", c.port());
            append(sb, p, USERNAME, c.username());
            append(sb, p, PASSWORD, c.password());
        }
        serviceCoordinates(collected).forEach((key, value) -> sb.append(key).append('=').append(value).append('\n'));
        return sb.toString();
    }

    private static void append(StringBuilder sb, String prefix, String field, String value) {
        if (value != null) {
            sb.append(prefix).append(field).append('=').append(value).append('\n');
        }
    }

    private static Coordinates coordinatesOf(String name, Map<String, String> fields) {
        String url = fields.get(URL);
        String host = null;
        String port = null;
        String authority = authorityOf(url);
        if (authority != null) {
            int colon = authority.lastIndexOf(':');
            if (colon > 0 && colon < authority.length() - 1 && allDigits(authority.substring(colon + 1))) {
                host = authority.substring(0, colon);
                port = authority.substring(colon + 1);
            } else {
                host = authority;
            }
        }
        return new Coordinates(name, url, host, port, fields.get(USERNAME), fields.get(PASSWORD));
    }

    /**
     * Extracts the authority ({@code host[:port]}) from a {@code jdbc:xxx://[userinfo@]authority/db?…} URL, without
     * its user info.
     *
     * <p>Everything is read before the first {@code ?} or {@code ;}, where the parameters and settings start (SQL
     * Server writes {@code jdbc:sqlserver://host:1433;databaseName=…}), since a parameter may hold an {@code @}, such
     * as an e-mail address. The user info runs through the <b>last</b> {@code @} there, as a password may hold a
     * {@code /} or a {@code :}: an {@code @} in the path is taken for its end too, which hides more than needed,
     * never less.</p>
     */
    private static String authorityOf(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        int headEnd = jdbcUrl.length();
        for (int i = 0; i < jdbcUrl.length(); i++) {
            char ch = jdbcUrl.charAt(i);
            if (ch == '?' || ch == ';') {
                headEnd = i;
                break;
            }
        }
        int slashes = jdbcUrl.indexOf("//");
        if (slashes < 0 || slashes >= headEnd) {
            return null;
        }
        int start = Math.max(slashes + 2, jdbcUrl.lastIndexOf('@', headEnd - 1) + 1);
        int end = start;
        while (end < headEnd && jdbcUrl.charAt(end) != '/') {
            end++;
        }
        String authority = jdbcUrl.substring(start, end);
        return authority.isEmpty() ? null : authority;
    }

    private static boolean isField(String s) {
        return s.equals(URL) || s.equals(USERNAME) || s.equals(PASSWORD);
    }

    private static boolean allDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The coordinates a service published for the developer, {@code vidocq.dev.<service>.<field>}, as
     * {@code <service>.<field>} in key order: the Keycloak token URL and admin console, for one (BUG-20261030-16).
     */
    static Map<String, String> serviceCoordinates(Map<String, String> collected) {
        Map<String, String> out = new TreeMap<>();
        collected.forEach((key, value) -> {
            if (key.startsWith(DEV_PREFIX) && !key.startsWith(DEV_PREFIX + "provided.")
                    && key.indexOf('.', DEV_PREFIX.length()) > 0) {
                out.put(key.substring(DEV_PREFIX.length()), value);
            }
        });
        return out;
    }
}

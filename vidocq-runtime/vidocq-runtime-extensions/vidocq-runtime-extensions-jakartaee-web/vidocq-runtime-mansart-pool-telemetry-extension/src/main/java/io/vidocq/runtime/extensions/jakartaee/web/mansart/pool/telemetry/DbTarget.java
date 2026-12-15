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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.telemetry;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The database a connection talks to, read from its JDBC URL: {@code db.system.name}, {@code db.namespace},
 * {@code server.address} and {@code server.port} of the OpenTelemetry database conventions.
 *
 * <p>The URL may carry credentials: user info before an {@code @} ({@code jdbc:postgresql://app:secret@host/db}, the
 * Oracle {@code jdbc:oracle:thin:scott/tiger@host:1521:orcl}), parameters and {@code ;} settings. None of them is
 * kept: the server is read after the last {@code @} of the authority (of an Oracle URL, before its parameters), the
 * namespace stops at the first parameter or setting, and a URL whose server cannot be told apart from its
 * credentials gives no server and no namespace at all, as one whose host or port is not well formed. An {@code @}
 * after the authority is the end of user info a password cut short, unless it is in the value of a user-like
 * parameter or setting ({@code ;user=app@server}). The URL is read in a single pass, with no pattern that can
 * backtrack.
 *
 * @param host {@code null} for an embedded database, or when the URL does not tell it safely
 * @param port {@code -1} when the URL gives none
 */
record DbTarget(String system, String namespace, String host, int port) {

    private static final String OTHER_SQL = "other_sql";

    /** The JDBC subprotocols whose convention name differs. */
    private static final Map<String, String> SYSTEMS = Map.of(
            "sqlserver", "microsoft.sql_server",
            "oracle", "oracle.db",
            "db2", "ibm.db2",
            "derby", "derby",
            "hsqldb", "hsqldb");

    private static final Pattern SUBPROTOCOL = Pattern.compile("^jdbc:([a-zA-Z0-9]+):(.*)$", Pattern.DOTALL);
    private static final Pattern H2_NAME = Pattern.compile("^(?:mem:|file:|tcp://[^/]+/|ssl://[^/]+/)?([^;]*)");

    private static final String AUTHORITY_START = "//";
    /** What ends an authority: user info may hold none of them unescaped. */
    private static final String AUTHORITY_ENDS = "/?#;";
    /** What ends a database name in a path: DB2 and Teradata put their settings after a {@code :} or a {@code ,}. */
    private static final String PATH_ENDS = ";?&#:,";
    /** What ends a part of an Oracle connect descriptor: host, port, service or SID. */
    private static final String ORACLE_ENDS = ":/?;#,";
    /** What starts the parameters of an Oracle URL. */
    private static final String ORACLE_PARAMETERS = "?;";
    /** What starts a parameter or a setting. */
    private static final String SEGMENT_STARTS = "?;&";
    /** The keys whose value may hold an {@code @}, such as {@code ;user=app@server} of Azure SQL. */
    private static final Set<String> AT_VALUE_KEYS = Set.of("user", "username", "uid", "mail", "email");
    private static final int MAX_PORT_DIGITS = 5;
    private static final int MAX_PORT = 65_535;

    static DbTarget of(String url) {
        if (url == null) {
            return new DbTarget(OTHER_SQL, null, null, -1);
        }
        Matcher sub = SUBPROTOCOL.matcher(url);
        if (!sub.matches()) {
            return new DbTarget(OTHER_SQL, null, null, -1);
        }
        String protocol = sub.group(1).toLowerCase(Locale.ROOT);
        String rest = sub.group(2);
        Server server = switch (protocol) {
            case "oracle" -> oracle(rest);
            case "h2" -> h2(rest);
            default -> authority(rest);
        };
        return new DbTarget(SYSTEMS.getOrDefault(protocol, protocol), safeName(server.namespace()), server.host(),
                server.port());
    }

    /**
     * {@code name}, or {@code null} when it holds an {@code @} or an {@code =}, which may be the rest of a credential
     * or a setting, or a control, format (bidirectional) or line separator character.
     */
    private static String safeName(String name) {
        if (name == null) {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            int type = Character.getType(c);
            if (c == '@' || c == '=' || Character.isISOControl(c) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                return null;
            }
        }
        return name;
    }

    /** {@code //[user[:password]@]host[:port][,host2...][/database][;settings][?parameters]}. */
    private static Server authority(String rest) {
        int open = rest.indexOf(AUTHORITY_START);
        if (open < 0 || !isSubProtocolNames(rest, open)) {
            return Server.NONE;
        }
        int start = open + AUTHORITY_START.length();
        int end = indexOfAny(rest, start, rest.length(), AUTHORITY_ENDS);
        if (holdsCredentialsBeyond(rest, end)) {
            return Server.NONE;
        }
        int at = end > start ? rest.lastIndexOf('@', end - 1) : -1;
        int hostStart = at >= start ? at + 1 : start;
        Server server = hostAndPort(rest, hostStart, indexOfAny(rest, hostStart, end, ","));
        if (server == null) {
            return Server.NONE;
        }
        String namespace = end < rest.length() && rest.charAt(end) == '/' ? nameAfter(rest, end, PATH_ENDS) : null;
        return new Server(namespace, server.host(), server.port());
    }

    /** What follows the separator at {@code separator}, up to one of {@code ends}; {@code null} when empty. */
    private static String nameAfter(String rest, int separator, String ends) {
        int nameEnd = indexOfAny(rest, separator + 1, rest.length(), ends);
        return nameEnd > separator + 1 ? rest.substring(separator + 1, nameEnd) : null;
    }

    /**
     * Whether an {@code @} from {@code from} on may close user info that a {@code /}, {@code ?} or {@code ;} of the
     * password cut short: any {@code @} in the path, or in a parameter or setting that is not {@code key=value} with
     * a key of {@link #AT_VALUE_KEYS}.
     */
    private static boolean holdsCredentialsBeyond(String rest, int from) {
        int length = rest.length();
        int segment = from;
        while (segment < length) {
            int next = indexOfAny(rest, segment + 1, length, SEGMENT_STARTS);
            if (!isFreeOfUserInfo(rest, segment, next)) {
                return true;
            }
            segment = next;
        }
        return false;
    }

    /** Whether {@code [start, end)}, a path or one parameter or setting, holds no {@code @} but in a user's value. */
    private static boolean isFreeOfUserInfo(String rest, int start, int end) {
        int at = indexOfAny(rest, start, end, "@");
        if (at == end) {
            return true;
        }
        if (SEGMENT_STARTS.indexOf(rest.charAt(start)) < 0) {
            return false;
        }
        int equals = indexOfAny(rest, start + 1, at, "=");
        return equals < at
                && AT_VALUE_KEYS.contains(rest.substring(start + 1, equals).trim().toLowerCase(Locale.ROOT));
    }

    /**
     * {@code thin:[user/password]@[//]host[:port][/service | :SID][?parameters]}, the server after the last {@code @}
     * before the parameters.
     */
    private static Server oracle(String rest) {
        int driver = rest.indexOf(':');
        int parameters = indexOfAny(rest, 0, rest.length(), ORACLE_PARAMETERS);
        int at = parameters > 0 ? rest.lastIndexOf('@', parameters - 1) : -1;
        if (driver <= 0 || at < driver || !isWord(rest, 0, driver) || holdsCredentialsBeyond(rest, parameters)) {
            return Server.NONE;
        }
        int start = at + 1;
        int scheme = rest.indexOf("://", start);
        if (rest.startsWith(AUTHORITY_START, start)) {
            start += AUTHORITY_START.length();
        } else if (scheme > start && isWord(rest, start, scheme)) {
            start = scheme + "://".length();
        }
        int length = rest.length();
        int hostEnd = start < length && rest.charAt(start) == '['
                ? rest.indexOf(']', start) + 1
                : indexOfAny(rest, start, length, ORACLE_ENDS);
        if (hostEnd <= 0) {
            return Server.NONE;
        }
        int serverEnd = hostEnd < length && rest.charAt(hostEnd) == ':'
                ? indexOfAny(rest, hostEnd + 1, length, ORACLE_ENDS)
                : hostEnd;
        Server server = hostAndPort(rest, start, serverEnd);
        if (server == null) {
            return Server.NONE;
        }
        String namespace = serverEnd < length && ":/".indexOf(rest.charAt(serverEnd)) >= 0
                ? nameAfter(rest, serverEnd, ORACLE_ENDS) : null;
        return new Server(namespace, server.host(), server.port());
    }

    /** The database's file or memory name; a server only for {@code tcp:} and {@code ssl:}. */
    private static Server h2(String rest) {
        Server server = rest.startsWith("tcp:") || rest.startsWith("ssl:") ? authority(rest) : Server.NONE;
        String namespace = server.namespace();
        Matcher name = H2_NAME.matcher(rest);
        if (name.find() && !name.group(1).isEmpty()) {
            String file = name.group(1);
            namespace = file.substring(Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\')) + 1);
        }
        return new Server(namespace, server.host(), server.port());
    }

    /**
     * {@code host[:port]} or {@code [ipv6][:port]} in {@code [from, to)}: {@link Server#NONE} when empty,
     * {@code null} when not well formed. A SQL Server instance name, {@code host\instance}, is dropped.
     */
    private static Server hostAndPort(String s, int from, int to) {
        if (from >= to) {
            return Server.NONE;
        }
        String host;
        int hostEnd;
        if (s.charAt(from) == '[') {
            int close = s.indexOf(']', from);
            if (close < 0 || close >= to) {
                return null;
            }
            host = s.substring(from + 1, close);
            hostEnd = close + 1;
        } else {
            hostEnd = indexOfAny(s, from, to, ":");
            host = s.substring(from, hostEnd);
            int instance = host.indexOf('\\');
            host = instance >= 0 ? host.substring(0, instance) : host;
        }
        if (!isHost(host, s.charAt(from) == '[')) {
            return null;
        }
        if (hostEnd == to) {
            return new Server(null, host, -1);
        }
        int port = s.charAt(hostEnd) == ':' ? port(s, hostEnd + 1, to) : -1;
        return port < 0 ? null : new Server(null, host, port);
    }

    /** Letters, digits, {@code .}, {@code -} and {@code _}; for an IPv6 literal, {@code :} and {@code %} too. */
    private static boolean isHost(String host, boolean ipv6) {
        if (host.isEmpty() || (ipv6 && host.indexOf(':') < 0)) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean allowed = isAsciiLetterOrDigit(c) || c == '.' || c == '-' || c == '_'
                    || (ipv6 && (c == ':' || c == '%'));
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    /** One to five digits, at most 65535; {@code -1} otherwise. */
    private static int port(String s, int from, int to) {
        if (from >= to || to - from > MAX_PORT_DIGITS) {
            return -1;
        }
        int port = 0;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            port = port * 10 + (c - '0');
        }
        return port <= MAX_PORT ? port : -1;
    }

    /** Whether {@code [0, end)} holds only sub-protocol names and colons, as {@code tcp:} or {@code loadbalance:}. */
    private static boolean isSubProtocolNames(String s, int end) {
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            if (!isAsciiLetterOrDigit(c) && c != ':' && c != '-' && c != '_') {
                return false;
            }
        }
        return true;
    }

    /** Whether {@code [from, to)}, never empty here, holds only ASCII letters and digits. */
    private static boolean isWord(String s, int from, int to) {
        for (int i = from; i < to; i++) {
            if (!isAsciiLetterOrDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /** The first index in {@code [from, to)} of one of {@code chars}, or {@code to}. */
    private static int indexOfAny(String s, int from, int to, String chars) {
        for (int i = from; i < to; i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return to;
    }

    /** What a URL tells of its server; every component may be missing. */
    private record Server(String namespace, String host, int port) {

        static final Server NONE = new Server(null, null, -1);
    }
}

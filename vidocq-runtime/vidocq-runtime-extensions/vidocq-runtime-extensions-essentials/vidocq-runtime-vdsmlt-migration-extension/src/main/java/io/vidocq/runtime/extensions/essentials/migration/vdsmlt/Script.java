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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One versioned SQL script, {@code V<version>__<description>.sql}.
 *
 * @param version     the version, its parts separated by dots, {@code _} in the file name read as a dot
 * @param description what it does, {@code _} in the file name turned into spaces
 * @param path        the path relative to its location, such as {@code v1/V2__add_price.sql}
 * @param text        the text of the script, as read
 */
record Script(String version, String description, String path, String text) {

    /** The most the history table holds of each column. */
    static final int MAX_VERSION = 50;
    static final int MAX_DESCRIPTION = 200;
    static final int MAX_PATH = 1000;

    private static final Pattern NAME = Pattern.compile("V(\\d++(?:[._]\\d++)*+)__(.+)\\.[sS][qQ][lL]");
    private static final char BYTE_ORDER_MARK = '\uFEFF';

    /** Orders versions part by part, numerically; a missing part is zero, so {@code 1} equals {@code 1.0}. */
    static final Comparator<String> VERSION_ORDER = Script::compareVersions;

    /**
     * Reads the name of a script.
     *
     * @param relativePath the path relative to its location
     * @param text         the text of the script
     * @return the script, or empty for a file that is not a {@code .sql} file, such as a README
     * @throws IllegalArgumentException for a {@code .sql} file whose name is not
     *                                  {@code V<version>__<description>.sql}, or whose version or description do
     *                                  not fit the history table, naming the file
     */
    static Optional<Script> parse(String relativePath, String text) {
        String name = relativePath.substring(relativePath.lastIndexOf('/') + 1);
        if (!name.regionMatches(true, name.length() - ".sql".length(), ".sql", 0, ".sql".length())) {
            return Optional.empty();
        }
        Matcher matcher = NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("vdsmlt: the script '" + relativePath + "' is not named"
                    + " V<version>__<description>.sql, such as V1__create_tables.sql: rename it, since a script"
                    + " that does not match would never run");
        }
        String version = matcher.group(1).replace('_', '.');
        String description = matcher.group(2).replace('_', ' ');
        if (version.length() > MAX_VERSION || description.length() > MAX_DESCRIPTION
                || relativePath.length() > MAX_PATH) {
            throw new IllegalArgumentException("vdsmlt: the script '" + relativePath + "' has a name the history table"
                    + " cannot hold (a version of at most " + MAX_VERSION + " characters, a description of at most "
                    + MAX_DESCRIPTION + ", a path of at most " + MAX_PATH + "): shorten it");
        }
        return Optional.of(new Script(version, description, relativePath, text));
    }

    /**
     * The SHA-256 of the text as lowercase hex, once a leading byte order mark is removed and {@code \r\n} and
     * {@code \r} are turned into {@code \n}, so that a checkout that converts line endings does not change it.
     */
    String checksum() {
        String normalized = text;
        if (!normalized.isEmpty() && normalized.charAt(0) == BYTE_ORDER_MARK) {
            normalized = normalized.substring(1);
        }
        normalized = normalized.replace("\r\n", "\n").replace('\r', '\n');
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
        }
    }

    private static int compareVersions(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int order = part(a, i).compareTo(part(b, i));
            if (order != 0) {
                return order;
            }
        }
        return 0;
    }

    private static BigInteger part(String[] parts, int index) {
        return index < parts.length ? new BigInteger(parts[index]) : BigInteger.ZERO;
    }
}

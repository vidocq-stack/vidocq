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
package io.vidocq.runtime.extensions.essentials.migration;

import java.util.List;
import java.util.regex.Pattern;

/**
 * One datasource to migrate. {@code locations} are where the backend reads its migrations (Flyway
 * locations); an empty list means "use the backend default".
 *
 * <p>It carries the datasource's password for the backend to connect with: {@link #toString()} masks it, and nothing
 * that goes to the log, the startup report or the dev console ever writes it. The JDBC URL may carry credentials too,
 * as user info, parameters or settings: {@link #toString()} shows its sub-protocol only, as
 * {@link #shownJdbcUrl(String)} does.
 *
 * @param failOnMissingLocations {@code vidocq.migration.failOnMissingLocations}: fail the boot when a
 *                               location holds nothing, instead of migrating nothing
 * @param cleanDisabled          {@code vidocq.migration[.<name>].cleanDisabled}: refuse to drop the schema's objects,
 *                               as the dev console's {@code clean-and-migrate} action asks; {@code true} unless the
 *                               application set it to {@code false}
 * @param historyTable           {@code vidocq.migration[.<name>].table}: the table the backend records the
 *                               migrations it applied in, possibly prefixed by a schema; {@code null} for the
 *                               backend's own default. The extension checks that it is an identifier, so a backend
 *                               may use it unquoted
 */
public record MigrationTarget(String dataSourceName, String jdbcUrl, String username, String password,
                              List<String> locations, boolean failOnMissingLocations, boolean cleanDisabled,
                              String historyTable) {

    /** An identifier, optionally prefixed by a schema of the same form: what a backend may use unquoted. */
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    private static final String JDBC = "jdbc:";
    private static final String ELLIPSIS = "…";
    private static final int MAX_SUB_PROTOCOL_LENGTH = 32;

    /** A target that keeps its history in the backend's default table. */
    public MigrationTarget(String dataSourceName, String jdbcUrl, String username, String password,
                           List<String> locations, boolean failOnMissingLocations, boolean cleanDisabled) {
        this(dataSourceName, jdbcUrl, username, password, locations, failOnMissingLocations, cleanDisabled, null);
    }

    /** A target whose schema is never cleaned. */
    public MigrationTarget(String dataSourceName, String jdbcUrl, String username, String password,
                           List<String> locations, boolean failOnMissingLocations) {
        this(dataSourceName, jdbcUrl, username, password, locations, failOnMissingLocations, true);
    }

    /** A target that migrates nothing, rather than failing, when a location holds nothing. */
    public MigrationTarget(String dataSourceName, String jdbcUrl, String username, String password,
                           List<String> locations) {
        this(dataSourceName, jdbcUrl, username, password, locations, false);
    }

    /**
     * Whether {@code name} may be a {@link #historyTable()}: an identifier of letters, digits and underscores, not
     * starting with a digit, optionally prefixed by a schema of the same form and a dot. The one definition, for the
     * extension that reads the key and for a backend that writes the name into SQL.
     *
     * @param name the candidate
     * @return {@code true} when it is such a name
     */
    public static boolean isHistoryTableName(String name) {
        return name != null && TABLE_NAME.matcher(name).matches();
    }

    /**
     * The components, the password masked: {@code ***} when there is one, {@code null} otherwise; the JDBC URL as
     * {@link #shownJdbcUrl(String)} shows it.
     */
    @Override
    public String toString() {
        return "MigrationTarget[dataSourceName=" + dataSourceName + ", jdbcUrl=" + shownJdbcUrl(jdbcUrl)
                + ", username=" + username + ", password=" + (password == null ? null : "***")
                + ", locations=" + locations + ", failOnMissingLocations=" + failOnMissingLocations
                + ", cleanDisabled=" + cleanDisabled + ", historyTable=" + historyTable + "]";
    }

    /**
     * A JDBC URL as a log line or an error message may show it: {@code jdbc:<sub-protocol>:…}, such as
     * {@code jdbc:postgresql:…}, since the rest may carry credentials and names the host. A URL without a readable
     * sub-protocol (ASCII letters, digits, {@code .}, {@code _} and {@code -}, at most 32 of them, after a
     * {@code jdbc:} of any case) shows {@code jdbc:…}, and so does {@code null}.
     *
     * @param jdbcUrl the URL as configured, or {@code null}
     * @return the URL reduced to its sub-protocol, never {@code null}
     */
    public static String shownJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.regionMatches(true, 0, JDBC, 0, JDBC.length())) {
            return JDBC + ELLIPSIS;
        }
        int start = JDBC.length();
        int end = start;
        int limit = Math.min(jdbcUrl.length(), start + MAX_SUB_PROTOCOL_LENGTH + 1);
        while (end < limit && isSubProtocolChar(jdbcUrl.charAt(end))) {
            end++;
        }
        boolean readable = end > start && end - start <= MAX_SUB_PROTOCOL_LENGTH
                && end < jdbcUrl.length() && jdbcUrl.charAt(end) == ':';
        return readable ? JDBC + jdbcUrl.substring(start, end) + ":" + ELLIPSIS : JDBC + ELLIPSIS;
    }

    private static boolean isSubProtocolChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
    }
}

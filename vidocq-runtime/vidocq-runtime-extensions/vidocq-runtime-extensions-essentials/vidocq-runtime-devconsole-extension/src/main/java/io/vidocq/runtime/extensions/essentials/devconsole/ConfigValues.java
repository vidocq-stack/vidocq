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

import io.vidocq.runtime.spi.SecretValues;
import io.vidocq.runtime.spi.report.LaunchMode;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What the {@code config} panel may show of a configured value, decided in the JVM before anything reaches the page:
 *
 * <ul>
 *   <li>outside a {@link LaunchMode#DEV dev} launch, nothing: {@value #NOT_SHOWN};</li>
 *   <li>for a key whose last segment names a secret, {@value #MASKED}, as {@code StartupReportSection.secret} writes
 *       it: {@code password}, {@code passwd}, {@code pwd}, {@code secret}, {@code token}, {@code key},
 *       {@code credential(s)}, {@code apikey}, {@code api-key} or {@code private-key}, in any case, alone or as the
 *       end of the segment, so {@code db.adminPassword} and {@code DB_PASSWORD} are secrets too;</li>
 *   <li>otherwise the value, without the credentials of a URL: the {@code user:password@} before its host becomes
 *       {@value #HIDDEN}{@code @}, and the value of a query parameter that names a secret by the same rule, such as
 *       {@code password=} or {@code pwd=}, becomes {@value #HIDDEN}.</li>
 * </ul>
 *
 * <p>The rule is on the key, never on the value: a value that merely contains the word {@code password} is shown
 * when its key names no secret. A false positive costs a masked value, never a leak.
 */
final class ConfigValues {

    /** What a secret key's value reads: that it is set, never what it is. */
    static final String MASKED = "configured";
    /** What every value reads outside a dev launch. */
    static final String NOT_SHOWN = "not shown outside dev";
    /** What replaces the credentials of a URL and the value of a secret query parameter. */
    static final String HIDDEN = "***";

    /** The words that make a key segment, or a query parameter, name a secret when it ends with one. */
    private static final List<String> SECRET_WORDS = List.of("password", "passwd", "pwd", "secret", "token", "key",
            "credentials", "credential", "apikey", "api-key", "private-key");

    /** A profile's prefix, {@code %dev.}, at the start of a key. */
    private static final Pattern PROFILE_PREFIX = Pattern.compile("^%[^.]+\\.");
    /** An index of a list or array key, {@code [0]}. */
    private static final Pattern INDEX = Pattern.compile("\\[\\d+]");

    /** What opens the authority of a URL after its scheme's colon. */
    private static final String AUTHORITY = "//";

    private ConfigValues() {
    }

    /**
     * What the panel shows of {@code value}, the value of {@code key}, in a launch of {@code mode}.
     *
     * @return the value to show, or {@code null} when {@code value} is {@code null} in a dev launch
     */
    static String shown(String key, String value, LaunchMode mode) {
        if (mode != LaunchMode.DEV) {
            return NOT_SHOWN;
        }
        if (isSecretKey(key)) {
            return MASKED;
        }
        return withoutCredentials(value);
    }

    /**
     * The key the configuration reads for {@code key} as a configuration writes it: without its {@code %profile.}
     * prefix, the quotes of its segments and its {@code [index]}es, so {@code %dev."db.password"[0]} is
     * {@code db.password}. What the console checks a key by, never a key it sets.
     */
    static String plainKey(String key) {
        String plain = PROFILE_PREFIX.matcher(key).replaceFirst("");
        return INDEX.matcher(plain).replaceAll("").replace("\"", "");
    }

    /**
     * Whether the last segment of the {@linkplain #plainKey plain key}, after its last dot, names a secret.
     *
     * @param key the configuration key, or {@code null}
     */
    static boolean isSecretKey(String key) {
        if (key == null) {
            return false;
        }
        String plain = plainKey(key);
        return namesSecret(plain.substring(plain.lastIndexOf('.') + 1));
    }

    /**
     * {@code value} without the user and password of any URL in it, and with the value of every query parameter
     * that names a secret replaced by {@value #HIDDEN}. Where a secret value ends is
     * {@link SecretValues#maskText}'s rule, as the value may be a log line: a {@code ;} setting at the next {@code ;},
     * a {@code ?} parameter at the next {@code &}, both at a blank, and what follows it that may be the rest of it is
     * hidden too.
     *
     * @param value the value, or {@code null}
     * @return the value to show, or {@code null}
     */
    static String withoutCredentials(String value) {
        if (value == null) {
            return null;
        }
        return SecretValues.maskText(withoutUrlUsers(value), ConfigValues::namesSecret);
    }

    /**
     * {@code value} with the user information of each URL, {@code scheme://user:password@}, replaced by
     * {@value #HIDDEN}{@code @}: up to the last {@code @} before the path or a blank, so a password holding an
     * unencoded {@code @} is removed whole. A scheme is a letter, then letters, digits, {@code +}, {@code .}, {@code :}
     * or {@code -}, so {@code jdbc:postgresql://} is one. Each run of scheme characters and each authority is read
     * once or twice, never once per position: the time is linear in the length, whatever the value holds.
     */
    private static String withoutUrlUsers(String value) {
        StringBuilder out = new StringBuilder(value.length());
        int copied = 0;
        int i = 0;
        while (i < value.length()) {
            int runEnd = i;
            while (runEnd < value.length() && isSchemeChar(value.charAt(runEnd))) {
                runEnd++;
            }
            int at = runEnd > i ? userInfoEnd(value, i, runEnd) : -1;
            if (at >= 0) {
                out.append(value, copied, runEnd + AUTHORITY.length()).append(HIDDEN).append('@');
                copied = at + 1;
                i = at + 1;
            } else {
                i = Math.max(runEnd, i + 1);
            }
        }
        return out.append(value, copied, value.length()).toString();
    }

    /**
     * Where the user information that follows the run of scheme characters {@code [start, end)} ends: its last
     * {@code @} before a {@code /} or a blank, when the run holds a letter before a final {@code :} that a {@code //}
     * follows; {@code -1} otherwise.
     */
    private static int userInfoEnd(String value, int start, int end) {
        if (value.charAt(end - 1) != ':' || !value.startsWith(AUTHORITY, end) || !hasLetter(value, start, end - 1)) {
            return -1;
        }
        int lastAt = -1;
        for (int i = end + AUTHORITY.length(); i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || Character.isWhitespace(c)) {
                break;
            }
            if (c == '@') {
                lastAt = i;
            }
        }
        return lastAt;
    }

    private static boolean hasLetter(String value, int from, int to) {
        for (int i = from; i < to; i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSchemeChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "+.:-".indexOf(c) >= 0;
    }

    private static boolean namesSecret(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String word : SECRET_WORDS) {
            if (lower.endsWith(word)) {
                return true;
            }
        }
        return false;
    }
}

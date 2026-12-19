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
 *   <li>for a key that names a secret, {@value #MASKED}, as {@code StartupReportSection.secret} writes it: its last
 *       segment ends with {@code password}, {@code passwd}, {@code pwd}, {@code secret}, {@code token}, {@code key},
 *       {@code credential(s)}, {@code apikey}, {@code api-key}, {@code private-key}, {@code passphrase} or {@code passcode}, in any case,
 *       digits after it ignored, so {@code db.adminPassword}, {@code DB_PASSWORD} and {@code url.password1} are secrets; or one of its
 *       segments, split at {@code .}, {@code -} and {@code _}, is such a word ({@code password}, {@code secret},
 *       {@code token}, ...), so {@code app.secret-key-base} and {@code oidc.client-secret.value} are too, unless the
 *       key ends with a neutral word such as {@code file} or {@code policy} ({@code db.password.file}); and for the headers
 *       of an OTLP exporter, {@code otel.exporter.otlp[.<signal>].headers} or {@code OTEL_EXPORTER_OTLP_HEADERS}
 *       ({@link SecretValues#isHeadersKey});</li>
 *   <li>otherwise the value, without the credentials of a URL: the {@code user:password@} after its {@code //}, or
 *       Oracle's {@code user/password@}, becomes {@value #HIDDEN}{@code @}, and the value of a query parameter that
 *       names a secret by the same rule, such as {@code password=} or {@code pwd=}, becomes {@value #HIDDEN}.</li>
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
            "credentials", "credential", "apikey", "api-key", "private-key", "passphrase", "passcode");

    /** The words that name a secret when a whole segment of a key, split at {@code .}, {@code -} and {@code _}, is one. */
    private static final List<String> SEGMENT_WORDS = List.of("password", "passwd", "pwd", "secret", "token",
            "credentials", "credential", "apikey", "passphrase", "passcode");

    /** What a key may end with, after a secret segment, without being a secret: where or how long, not what. */
    private static final List<String> NEUTRAL_ENDS = List.of("file", "path", "dir", "policy", "lifetime", "ttl",
            "expiry", "expiration", "length", "header", "name", "algorithm", "enabled", "location", "url");

    /** A profile's prefix, {@code %dev.}, at the start of a key. */
    private static final Pattern PROFILE_PREFIX = Pattern.compile("^%[^.]+\\.");
    /** An index of a list or array key, {@code [0]}. */
    private static final Pattern INDEX = Pattern.compile("\\[\\d+]");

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
     * Whether the last segment of the {@linkplain #plainKey plain key}, after its last dot, names a secret, or the key
     * names the headers of an OTLP exporter ({@link SecretValues#isHeadersKey}).
     *
     * @param key the configuration key, or {@code null}
     */
    static boolean isSecretKey(String key) {
        if (key == null) {
            return false;
        }
        String plain = plainKey(key);
        return namesSecret(plain) || SecretValues.isHeadersKey(plain);
    }

    /**
     * {@code value} without the user and password of any URL in it, and with the value of every query parameter
     * that names a secret replaced by {@value #HIDDEN}: {@link SecretValues#maskText}'s rule, as the value may be a
     * log line. The user information after a {@code //} runs to its last {@code @}, so a password holding a
     * {@code /} or an {@code @} is hidden whole, and so is Oracle's {@code jdbc:oracle:thin:user/password@}. A
     * {@code ;} setting ends at the next {@code ;}, a {@code ?} parameter at the next {@code &}, both at a blank, and
     * what follows it that may be the rest of it is hidden too.
     *
     * @param value the value, or {@code null}
     * @return the value to show, or {@code null}
     */
    static String withoutCredentials(String value) {
        if (value == null) {
            return null;
        }
        return SecretValues.maskText(value, ConfigValues::namesSecret);
    }

    /**
     * Whether {@code name}, a configuration key or the key of a query parameter, names a secret: its last segment ends
     * with a secret word, digits ending that word read apart ({@code password1}); or one of its segments, split at
     * {@code -} and {@code _} too, is a secret word ({@code secret-key-base}, {@code client-secret.value}), unless the
     * key ends with a neutral word ({@code db.password.file}).
     */
    static boolean namesSecret(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String last = withoutTrailingDigits(lower.substring(dot + 1));
        for (String word : SECRET_WORDS) {
            if (last.endsWith(word)) {
                return true;
            }
        }
        if (NEUTRAL_ENDS.contains(last)) {
            return false;
        }
        int start = 0;
        for (int i = 0; i <= lower.length(); i++) {
            if (i == lower.length() || isSegmentSeparator(lower.charAt(i))) {
                if (i > start && SEGMENT_WORDS.contains(withoutTrailingDigits(lower.substring(start, i)))) {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    private static boolean isSegmentSeparator(char c) {
        return c == '.' || c == '-' || c == '_';
    }

    private static String withoutTrailingDigits(String text) {
        int end = text.length();
        while (end > 0 && Character.isDigit(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}

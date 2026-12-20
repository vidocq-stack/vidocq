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

import io.vidocq.runtime.spi.SecretValues;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Whether a configuration key names a secret, and how to strip credentials out of a value — the rule the
 * {@linkplain StateFile state file} (spec §4.2) uses so that "secrets never enter the file."
 */
public final class SecretMasking {

    private static final List<String> SECRET_ENDINGS = List.of(
            "password", "passwd", "pwd", "secret", "token", "key",
            "credential", "credentials", "apikey", "api-key", "private-key");

    private SecretMasking() {}

    /**
     * Whether the last dot-separated segment of {@code key}, lower-cased, names a secret (spec §4.2), or the key names
     * the headers of an OTLP exporter, which carry its credentials ({@link SecretValues#isHeadersKey}).
     */
    public static boolean isSecret(String key) {
        String last = key.substring(key.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return SECRET_ENDINGS.stream().anyMatch(last::endsWith) || SecretValues.isHeadersKey(key);
    }

    /**
     * Whether the property {@code key}={@code value} holds a secret: its key names one ({@link #isSecret(String)}), or
     * its value carries credentials, which {@link #withoutCredentials(String)} removes.
     */
    public static boolean holdsSecret(String key, String value) {
        return isSecret(key) || !Objects.equals(withoutCredentials(value), value);
    }

    /**
     * {@code value} without the user information of a URL, the {@code user:password@} after its {@code //} up to the
     * last {@code @}, so that a password holding a {@code /} is removed whole, or Oracle's {@code user/password@}, and
     * with every secret parameter's value replaced by {@code ***}. A parameter is secret under the very same rule as
     * a configuration key ({@link #isSecret(String)} on its name), so the two can never drift apart, or under the
     * runtime's rule for secret parameters ({@link SecretValues#holdsSecretWord}, on the name decoded); a non-secret
     * parameter (e.g. {@code user}, {@code ssl}, {@code sslmode}) is left untouched. Where a secret value ends, and
     * the JSON members, headers and options masked too, are {@link SecretValues#maskValue}'s rule: a {@code ;}
     * setting at the next {@code ;}, a {@code ?} parameter at the next {@code &}, and what follows it that may be the
     * rest of it is masked too. Returns {@code null} for a {@code null} value.
     */
    public static String withoutCredentials(String value) {
        if (value == null) {
            return null;
        }
        return SecretValues.maskValue(value, key -> isSecret(key) || SecretValues.holdsSecretWord(key));
    }
}

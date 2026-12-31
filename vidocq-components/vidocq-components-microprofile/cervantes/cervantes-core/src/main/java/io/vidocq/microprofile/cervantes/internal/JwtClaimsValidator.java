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
package io.vidocq.microprofile.cervantes.internal;

import java.math.BigDecimal;
import io.vidocq.microprofile.cervantes.api.JwtConfig;
import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Validates the temporal and matching claims of a JWT according to a {@link JwtConfig}.
 *
 * <ul>
 * <li>{@code exp}: rejected if {@code exp + skew < now}; absence rejected if {@code requireExpiration}.</li>
 * <li>{@code iat}: rejected if {@code iat > exp} (token issued after its expiry).</li>
 * <li>{@code nbf}: rejected if {@code nbf - skew > now}.</li>
 * <li>{@code iss}: if an issuer is configured, it must match exactly.</li>
 * <li>{@code aud}: if audiences are configured, the intersection with {@code aud} must be non-empty.</li>
 * <li>Token age: if {@code mp.jwt.verify.token.age} is configured, a token without {@code iat}, or with
 *       {@code now - iat > tokenAge}, is rejected.</li>
 * <li>Identity: at least one claim among {@code upn}, {@code preferred_username}, {@code sub} must be present.</li>
 * </ul>
 */
final class JwtClaimsValidator {

    void validate(JsonObject claims, JwtConfig config, Clock clock) throws JwtValidationException {
        validateTimes(claims, config, clock.instant().getEpochSecond());
        validateIssuer(claims, config);
        validateAudience(claims, config);
        validatePrincipal(claims);
    }

    /** {@code exp}, {@code iat} and {@code nbf} (RFC 7519 §4.1.4-6), then the token age (MP JWT §9.2.1). */
    private static void validateTimes(JsonObject claims, JwtConfig config, long now) throws JwtValidationException {
        long skew = config.clockSkew().toSeconds();

        BigDecimal exp = numberOrNull(claims, "exp");
        if (exp == null) {
            if (config.requireExpiration()) throw new JwtValidationException("missing required 'exp' claim");
        } else if (exp.compareTo(BigDecimal.valueOf(now - skew)) < 0) {
            throw new JwtValidationException("token has expired");
        }

        BigDecimal iat = numberOrNull(claims, "iat");
        if (iat != null && exp != null && iat.compareTo(exp) > 0) {
            throw new JwtValidationException("token 'iat' claim is older than 'exp' claim (iat > exp)");
        }

        //MP JWT spec §9.2.1: mp.jwt.verify.token.age — reject if now - iat > tokenAge (in seconds)
        Optional<Long> tokenAge = config.tokenAge();
        if (tokenAge.isPresent()) {
            if (iat == null) {
                throw new JwtValidationException("missing 'iat' claim, required by mp.jwt.verify.token.age");
            }
            if (iat.compareTo(BigDecimal.valueOf(now).add(BigDecimal.valueOf(skew))) > 0) {
                throw new JwtValidationException("token 'iat' claim is in the future");
            }
            if (iat.compareTo(BigDecimal.valueOf(now).subtract(BigDecimal.valueOf(tokenAge.get()))) < 0) {
                throw new JwtValidationException("token is older than mp.jwt.verify.token.age=" + tokenAge.get() + "s");
            }
        }

        BigDecimal nbf = numberOrNull(claims, "nbf");
        if (nbf != null && nbf.compareTo(BigDecimal.valueOf(now).add(BigDecimal.valueOf(skew))) > 0) {
            throw new JwtValidationException("token is not yet valid ('nbf' in the future)");
        }
    }

    private static void validateIssuer(JsonObject claims, JwtConfig config) throws JwtValidationException {
        Optional<String> issuer = config.issuer();
        if (issuer.isPresent() && !issuer.get().equals(stringOrNull(claims, "iss"))) {
            throw new JwtValidationException("issuer mismatch (expected '" + issuer.get() + "')");
        }
    }

    private static void validateAudience(JsonObject claims, JwtConfig config) throws JwtValidationException {
        if (!config.audiences().isEmpty()) {
            Set<String> aud = audienceOf(claims);
            if (aud.stream().noneMatch(config.audiences()::contains)) {
                throw new JwtValidationException("audience mismatch (none of " + config.audiences() + ")");
            }
        }
    }

    /** MP JWT spec §4.1: the principal name must come from {@code upn}, {@code preferred_username} or {@code sub}. */
    private static void validatePrincipal(JsonObject claims) throws JwtValidationException {
        String upn = stringOrNull(claims, "upn");
        String preferred = stringOrNull(claims, "preferred_username");
        String sub = stringOrNull(claims, "sub");
        if (upn == null && preferred == null && sub == null) {
            throw new JwtValidationException("token must have at least one of 'upn', 'preferred_username', or 'sub' claims");
        }
    }

    private static BigDecimal numberOrNull(JsonObject claims, String name) throws JwtValidationException {
        JsonValue v = claims.get(name);
        if (v == null || v.getValueType() == JsonValue.ValueType.NULL) return null;
        if (v instanceof JsonNumber n) return n.bigDecimalValue(); // a NumericDate may be past a long
        throw new JwtValidationException("claim '" + name + "' must be a number");
    }

    private static String stringOrNull(JsonObject claims, String name) {
        JsonValue v = claims.get(name);
        return (v instanceof JsonString s) ? s.getString() : null;
    }

    /** The {@code aud} claim may be a single string or an array of strings (RFC 7519 §4.1.3). */
    private static Set<String> audienceOf(JsonObject claims) {
        JsonValue v = claims.get("aud");
        Set<String> out = new LinkedHashSet<>();
        if (v instanceof JsonString s) {
            out.add(s.getString());
        } else if (v != null && v.getValueType() == JsonValue.ValueType.ARRAY) {
            for (JsonValue item : v.asJsonArray()) {
                if (item instanceof JsonString s) out.add(s.getString());
            }
        }
        return out;
    }
}

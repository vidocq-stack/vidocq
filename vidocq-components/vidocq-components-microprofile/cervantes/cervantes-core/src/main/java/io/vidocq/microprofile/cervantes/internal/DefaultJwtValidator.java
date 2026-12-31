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

import io.vidocq.microprofile.cervantes.api.JwtConfig;
import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import io.vidocq.microprofile.cervantes.api.JwtValidator;
import io.vidocq.microprofile.cervantes.api.KeyResolver;
import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.security.PublicKey;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link JwtValidator} Reference Implementation: header parsing → algorithm allow-list → key resolution →
 * signature check over the raw segments → payload parsing → validation of claims, then build the
 * {@link JsonWebToken}. The payload is never parsed under a signature that does not hold.
 *
 * <p>Immutable and thread-safe (employees are unstated). {@link Clock} for injection
 * makes time-based validation testable.</p>
 */
public final class DefaultJwtValidator implements JwtValidator {

    private final JwtParser parser = new JwtParser();
    private final JwtSignatureVerifier verifier = new JwtSignatureVerifier();
    private final JwtClaimsValidator claimsValidator = new JwtClaimsValidator();

    private final KeyResolver keyResolver;
    private final JwtConfig config;
    private final Clock clock;
    private final JweDecryptor decryptor; //null: decryption JWE (M5)

    public DefaultJwtValidator(KeyResolver keyResolver, JwtConfig config) {
        this(keyResolver, config, Clock.systemUTC(), null);
    }

    public DefaultJwtValidator(KeyResolver keyResolver, JwtConfig config, Clock clock) {
        this(keyResolver, config, clock, null);
    }

    public DefaultJwtValidator(KeyResolver keyResolver, JwtConfig config, Clock clock, JweDecryptor decryptor) {
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.decryptor = decryptor;
    }

    @Override
    public JsonWebToken validate(String token) throws JwtValidationException {
        ParsedJwt jwt = parser.parse(decryptIfEncrypted(token));

        // No extension is understood here: a header that makes one critical cannot be honoured (RFC 7515, 4.1.11).
        if (jwt.header().containsKey("crit")) {
            throw new JwtValidationException("unsupported 'crit' header");
        }
        String algName = headerString(jwt, "alg");
        SignatureAlgorithm alg = SignatureAlgorithm.fromJoseName(algName)
                .orElseThrow(() -> new JwtValidationException("unsupported or missing 'alg' header: " + algName));

        checkAllowed(alg, config.requiredAlgorithm());

        String kid = headerString(jwt, "kid");
        PublicKey key = keyResolver.resolve(kid, alg)
                .orElseThrow(() -> new JwtValidationException("no verification key found (kid=" + kid + ")"));

        if (!verifier.verify(jwt, key, alg)) {
            throw new JwtValidationException("invalid signature");
        }

        // The payload is decoded and parsed only now, under a signature that holds.
        JsonObject claims = parser.readClaims(jwt);
        claimsValidator.validate(claims, config, clock);
        return new DefaultJsonWebToken(claims, jwt.rawToken());
    }

    /**
     * If the token is a compact JWE (5 parts), decipher it in nested JWS sound; if not the
     * returns as is. A JWE received without configured decryption key is rejected.
     * A JWS received while encryption is required ({@code config.encryptionRequired()}) is rejected.
     */
    private String decryptIfEncrypted(String token) throws JwtValidationException {
        if (token == null) {
            return null; //the parser will lift "empty token"
        }
        long dots = token.chars().filter(c -> c == '.').count();
        if (dots == 4) { //5 parts → JWE
            if (decryptor == null) {
                throw new JwtValidationException("received an encrypted JWT (JWE) but no decryption key is configured");
            }
            return decryptor.decryptToCompactJws(token);
        }
        //JWS (3 parts) — reject if encryption is required by the config
        if (config.encryptionRequired()) {
            throw new JwtValidationException("token must be encrypted (JWE) but received a signed-only token (JWS)");
        }
        return token; // the parser validates the exact shape
    }

    /**
     * The algorithm allow-list. A configured {@code mp.jwt.verify.publickey.algorithm} is the only algorithm accepted:
     * the same key family is not enough, an {@code RS512} token is refused when {@code RS256} is configured. Unset, the
     * list is what MP JWT 2.2 requires, {@code RS256} and {@code ES256}; the other algorithms must be configured.
     */
    private static void checkAllowed(SignatureAlgorithm alg, Optional<SignatureAlgorithm> required)
            throws JwtValidationException {
        if (required.isPresent()) {
            if (required.get() != alg) {
                throw new JwtValidationException("token algorithm " + alg.name()
                        + " does not match the configured mp.jwt.verify.publickey.algorithm=" + required.get().name());
            }
        } else if (alg != SignatureAlgorithm.RS256 && alg != SignatureAlgorithm.ES256) {
            throw new JwtValidationException("token algorithm " + alg.name()
                    + " is accepted only when mp.jwt.verify.publickey.algorithm=" + alg.name()
                    + " is configured (unset, only RS256 and ES256 are accepted)");
        }
    }

    private static String headerString(ParsedJwt jwt, String name) {
        JsonValue v = jwt.header().get(name);
        return (v instanceof JsonString s) ? s.getString() : null;
    }
}

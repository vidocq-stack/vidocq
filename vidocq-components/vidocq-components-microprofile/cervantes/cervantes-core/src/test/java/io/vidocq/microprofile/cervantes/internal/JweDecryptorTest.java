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
import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tokens MicroProfile JWT 2.2 (JWE, <em>sign-then-encrypt</em>): RSA-OAEP-256 + A256GCM.
 */
class JweDecryptorTest {

    private static final Instant NOW = Instant.parse("2026-05-26T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ISS = "https://issuer.vidocq.dev";

    private static KeyPair issuer; //signature of the issuer
    private static KeyPair recipient; //encryption for the recipient

    @BeforeAll
    static void keys() throws Exception {
        issuer = TestJwts.rsaKeyPair();
        recipient = TestJwts.rsaKeyPair();
    }

    private static String signedJws() throws Exception {
        JsonObject claims = Json.createObjectBuilder()
                .add("iss", ISS)
                .add("sub", "u-jwe")
                .add("exp", NOW.getEpochSecond() + 3600)
                .build();
        return TestJwts.sign(TestJwts.header(SignatureAlgorithm.RS256, null), claims, issuer.getPrivate(),
                SignatureAlgorithm.RS256);
    }

    private static DefaultJwtValidator decryptingValidator() {
        return new DefaultJwtValidator(
                new ConfiguredKeyResolver(issuer.getPublic()),
                JwtConfig.forIssuer(ISS),
                CLOCK,
                new JweDecryptor(recipient.getPrivate()));
    }

    @Test
    void encryptedToken_isDecryptedThenValidated() throws Exception {
        String jwe = TestJwe.encrypt(signedJws(), recipient.getPublic());
        JsonWebToken jwt = decryptingValidator().validate(jwe);
        assertEquals("u-jwe", jwt.getSubject());
    }

    @Test
    void plainSignedToken_stillValidatedByDecryptingValidator() throws Exception {
        JsonWebToken jwt = decryptingValidator().validate(signedJws()); //3 parts → JWS path
        assertEquals("u-jwe", jwt.getSubject());
    }

    @Test
    void encryptedToken_withoutDecryptionKey_isRejected() throws Exception {
        String jwe = TestJwe.encrypt(signedJws(), recipient.getPublic());
        DefaultJwtValidator noDecrypt = new DefaultJwtValidator(
                new ConfiguredKeyResolver(issuer.getPublic()), JwtConfig.forIssuer(ISS), CLOCK);
        assertThrows(JwtValidationException.class, () -> noDecrypt.validate(jwe));
    }

    @Test
    void tamperedCiphertext_isRejected() throws Exception {
        String jwe = TestJwe.encrypt(signedJws(), recipient.getPublic());
        String[] parts = jwe.split("\\.", -1);
        //alters a ciphertext character → GCM authentication must fail
        char[] ct = parts[3].toCharArray();
        ct[0] = (ct[0] == 'A') ? 'B' : 'A';
        parts[3] = new String(ct);
        String tampered = String.join(".", parts);
        assertThrows(JwtValidationException.class, () -> decryptingValidator().validate(tampered));
    }

    @Test
    void wrongDecryptionKey_isRejected() throws Exception {
        String jwe = TestJwe.encrypt(signedJws(), recipient.getPublic());
        KeyPair otherEnc = TestJwts.rsaKeyPair();
        DefaultJwtValidator wrongKey = new DefaultJwtValidator(
                new ConfiguredKeyResolver(issuer.getPublic()), JwtConfig.forIssuer(ISS), CLOCK,
                new JweDecryptor(otherEnc.getPrivate()));
        assertThrows(JwtValidationException.class, () -> wrongKey.validate(jwe));
    }
}

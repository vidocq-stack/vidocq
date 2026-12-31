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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;
import org.junit.jupiter.api.Test;

import io.vidocq.microprofile.cervantes.api.JwtConfig;
import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import jakarta.json.Json;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * A token is accepted only when its signature, its header and its claims allow it, and everything else is a
 * {@link JwtValidationException}: never another exception, which the caller would see as a 500.
 *
 * <p>The keys are made for the run, so a fuzzer cannot sign: the targets that must reach the claims sign its
 * input themselves.</p>
 */
class JwtFuzzTest {

    private static final long NOW = 1798070400;
    private static final long SKEW = 60;
    private static final long AGE = 3600;
    private static final String ISSUER = "https://issuer.vidocq.dev";
    private static final String AUDIENCE = "app";
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final byte[] CLAIMS = ("{\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"sub\":\"ada\",\"exp\":"
            + (NOW + 600) + ",\"iat\":" + NOW + "}").getBytes(UTF_8);
    private static final byte[] RS256 = "{\"alg\":\"RS256\"}".getBytes(UTF_8);

    private static final byte[] JWE_HEADER =
            "{\"alg\":\"RSA-OAEP-256\",\"enc\":\"A256GCM\",\"cty\":\"JWT\"}".getBytes(UTF_8);

    private static final KeyPair RSA = keys("RSA");
    private static final KeyPair EC = keys("EC");
    private static final KeyPair RECIPIENT = keys("RSA");
    private static final DefaultJwtValidator VALIDATOR = new DefaultJwtValidator(
            (_, algorithm) -> Optional.of(
                    algorithm.family() == SignatureAlgorithm.Family.EC ? EC.getPublic() : RSA.getPublic()),
            new JwtConfig(Optional.of(ISSUER), Set.of(AUDIENCE), java.time.Duration.ofSeconds(SKEW), true,
                    Optional.of(AGE), false),
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), new JweDecryptor(RECIPIENT.getPrivate()));
    private static final String SIGNED = signed(RS256, CLAIMS, RSA.getPrivate());

    /** The targets that sign their input do reach the claims: a refusal there is about the input. */
    @Test
    void theRunSignsWhatItsValidatorAccepts() throws JwtValidationException {
        assertEquals("ada", VALIDATOR.validate(SIGNED).getName());
        assertEquals("ada", VALIDATOR.validate(encrypted(
                JWE_HEADER, SIGNED.getBytes(US_ASCII))).getName());
    }

    @DictionaryEntries({"eyJhbGciOiJSUzI1NiJ9", "eyJhbGciOiJFUzI1NiJ9", ".", "e30", "AAAA", "=", "_", "-"})
    @FuzzTest
    void token(byte[] input) {
        try {
            VALIDATOR.validate(new String(input, UTF_8));
        } catch (JwtValidationException _) {
            return;
        }
        fail("a token nobody signed was accepted");
    }

    @DictionaryEntries({
        "\"iss\":", "\"sub\":", "\"aud\":", "\"exp\":", "\"nbf\":", "\"iat\":", "\"upn\":",
        "\"preferred_username\":", "\"groups\":", "\"jti\":", "\"auth_time\":", "\"updated_at\":",
        "\"raw_token\":", "\"https://issuer.vidocq.dev\"", "\"app\"", "null", "true", "{}", "[]", "1e19", "-1e19",
        "1e400", "9223372036854775807", "18446744073709551617", "1798071000", "0.5"
    })
    @FuzzTest
    void claims(byte[] input) {
        JsonWebToken token;
        try {
            token = VALIDATOR.validate(signed(RS256, input, RSA.getPrivate()));
        } catch (JwtValidationException _) {
            return;
        }
        JsonObject claims = json(input);
        assertEquals(ISSUER, token.getIssuer());
        assertTrue(token.getAudience().contains(AUDIENCE), "audience");
        BigDecimal expiry = number(claims, "exp");
        assertNotNull(expiry, "accepted without exp");
        assertTrue(expiry.compareTo(BigDecimal.valueOf(NOW - SKEW)) >= 0, "accepted once expired");
        BigDecimal notBefore = number(claims, "nbf");
        if (notBefore != null) {
            assertTrue(notBefore.compareTo(BigDecimal.valueOf(NOW + SKEW + 1)) < 0, "accepted before its time");
        }
        BigDecimal issuedAt = number(claims, "iat");
        assertNotNull(issuedAt, "accepted with no age to check");
        assertTrue(issuedAt.compareTo(BigDecimal.valueOf(NOW - AGE - 1)) > 0, "accepted past its age");
        readEveryClaim(token);
        claims.forEach((name, value) -> sameValue(name, value, token.getClaim(name)));
    }

    @DictionaryEntries({
        "\"alg\":", "\"kid\":", "\"typ\":", "\"RS256\"", "\"RS512\"", "\"ES256\"", "\"HS256\"", "\"none\"",
        "\"crit\":", "\"b64\":", "null", "false"
    })
    @FuzzTest
    void header(byte[] input) {
        try {
            VALIDATOR.validate(signed(input, CLAIMS, RSA.getPrivate()));
        } catch (JwtValidationException _) {
            return;
        }
        JsonObject accepted = json(input);
        assertEquals("RS256", string(accepted, "alg"));
        assertFalse(accepted.containsKey("crit"), "a critical extension was accepted");
    }

    @DictionaryEntries({
        "\"alg\":", "\"enc\":", "\"cty\":", "\"zip\":", "\"crit\":", "\"RSA-OAEP\"", "\"RSA-OAEP-256\"",
        "\"dir\"", "\"A256GCM\"", "\"A128GCM\"", "\"JWT\"", "\"jwt\""
    })
    @FuzzTest
    void encryptionHeader(byte[] input) {
        try {
            VALIDATOR.validate(encrypted(input, SIGNED.getBytes(US_ASCII)));
        } catch (JwtValidationException _) {
            return;
        }
        JsonObject header = json(input);
        assertTrue(JweDecryptor.SUPPORTED_ALGORITHMS.contains(string(header, "alg")), "alg");
        assertEquals("A256GCM", string(header, "enc"));
        assertTrue("JWT".equalsIgnoreCase(string(header, "cty")), "cty");
    }

    /** What comes out of the decryption is as untrusted as what goes in: anyone can encrypt for the recipient. */
    @FuzzTest
    void encrypted(byte[] nested) {
        try {
            VALIDATOR.validate(encrypted(JWE_HEADER, nested));
        } catch (JwtValidationException _) {
            return;
        }
        assertEquals(SIGNED, new String(nested, UTF_8), "an encrypted token nobody signed was accepted");
    }

    @FuzzTest
    void ecSignature(byte[] input) {
        String unsigned = B64URL.encodeToString("{\"alg\":\"ES256\"}".getBytes(UTF_8)) + "."
                + B64URL.encodeToString(CLAIMS);
        try {
            VALIDATOR.validate(unsigned + "." + B64URL.encodeToString(input));
        } catch (JwtValidationException _) {
            return;
        }
        fail("a signature nobody made was accepted");
    }

    @DictionaryEntries({
        "\"keys\":", "\"kty\":", "\"kid\":", "\"use\":", "\"enc\"", "\"RSA\"", "\"EC\"", "\"oct\"", "\"crv\":",
        "\"P-256\"", "\"P-384\"", "\"P-521\"", "\"n\":", "\"e\":", "\"x\":", "\"y\":", "\"d\":", "\"p\":", "\"q\":",
        "\"dp\":", "\"dq\":", "\"qi\":", "\"AQAB\"", "\"AA\""
    })
    @FuzzTest
    void jwks(byte[] input) {
        try {
            Jwks keys = JwkParser.parse(input);
            assertTrue(keys.all().containsAll(keys.byKid().values()), "a key known by id only");
        } catch (JwtValidationException _) {
            // not a document of keys
        }
        try {
            assertNotNull(JwkParser.parsePrivateKey(input));
        } catch (JwtValidationException _) {
            // no private key in it
        }
    }

    /** What an application reads from an accepted token: every claim answers. */
    private static void readEveryClaim(JsonWebToken token) {
        assertNotNull(token.getName(), "a principal without a name");
        for (String name : token.getClaimNames()) {
            token.getClaim(name);
        }
        token.getGroups();
        token.getSubject();
        token.getTokenID();
        // Both are default methods of the API that unbox the claim: only a claim the token has.
        token.getExpirationTime();
        if (token.getClaimNames().contains("iat") && token.getClaim("iat") != null) {
            token.getIssuedAtTime();
        }
        assertNotNull(token.toString());
    }

    /** A claim read back is the claim the token holds, not another value. */
    private static void sameValue(String name, JsonValue value, Object read) {
        switch (name) {
            case "exp", "iat", "nbf", "auth_time", "updated_at" -> {
                if (value instanceof JsonNumber number) {
                    BigDecimal held = number.bigDecimalValue().max(BigDecimal.valueOf(Long.MIN_VALUE))
                            .min(BigDecimal.valueOf(Long.MAX_VALUE));
                    assertEquals(held.longValue(), read, name);
                }
            }
            case "sub", "jti", "iss", "upn", "preferred_username" -> assertEquals(
                    value instanceof JsonString text ? text.getString() : null, read, name);
            case "groups", "aud", "raw_token" -> {
                // a set of strings, and the token itself: not the value as written
            }
            default -> {
                if (value instanceof JsonNumber number && number.isIntegral()) {
                    BigDecimal held = number.bigDecimalValue();
                    BigDecimal answered = read instanceof JsonNumber kept
                            ? kept.bigDecimalValue() : BigDecimal.valueOf((Long) read);
                    assertEquals(0, held.compareTo(answered), name);
                }
            }
        }
    }

    private static BigDecimal number(JsonObject claims, String name) {
        return claims.get(name) instanceof JsonNumber number ? number.bigDecimalValue() : null;
    }

    private static String string(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString text ? text.getString() : null;
    }

    private static JsonObject json(byte[] document) {
        try (var reader = Json.createReader(new ByteArrayInputStream(document))) {
            return reader.readObject();
        }
    }

    private static KeyPair keys(String algorithm) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            if ("EC".equals(algorithm)) {
                generator.initialize(new ECGenParameterSpec("secp256r1"));
            } else {
                generator.initialize(2048);
            }
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String signed(byte[] header, byte[] claims, PrivateKey key) {
        String input = B64URL.encodeToString(header) + "." + B64URL.encodeToString(claims);
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update(input.getBytes(US_ASCII));
            return input + "." + B64URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A JWE of {@code nested} for the recipient, under whatever the header claims: anyone can write one. */
    private static String encrypted(byte[] header, byte[] nested) {
        String protectedHeader = B64URL.encodeToString(header);
        boolean sha1 = new String(header, UTF_8).contains("\"RSA-OAEP\"");
        SecureRandom random = new SecureRandom();
        byte[] key = new byte[32];
        byte[] vector = new byte[12];
        random.nextBytes(key);
        random.nextBytes(vector);
        try {
            Cipher content = Cipher.getInstance("AES/GCM/NoPadding");
            content.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, vector));
            content.updateAAD(protectedHeader.getBytes(US_ASCII));
            byte[] sealed = content.doFinal(nested);
            Cipher wrap = Cipher.getInstance("RSA/ECB/OAEPPadding");
            MGF1ParameterSpec mask = sha1 ? MGF1ParameterSpec.SHA1 : MGF1ParameterSpec.SHA256;
            wrap.init(Cipher.ENCRYPT_MODE, RECIPIENT.getPublic(),
                    new OAEPParameterSpec(mask.getDigestAlgorithm(), "MGF1", mask, PSource.PSpecified.DEFAULT));
            return String.join(".", protectedHeader, B64URL.encodeToString(wrap.doFinal(key)),
                    B64URL.encodeToString(vector),
                    B64URL.encodeToString(Arrays.copyOfRange(sealed, 0, sealed.length - 16)),
                    B64URL.encodeToString(Arrays.copyOfRange(sealed, sealed.length - 16, sealed.length)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

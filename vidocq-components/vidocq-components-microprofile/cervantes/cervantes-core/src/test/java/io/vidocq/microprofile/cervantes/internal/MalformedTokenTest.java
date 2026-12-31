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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whatever a client writes in place of a token is a refused token, a {@link JwtValidationException}, never another
 * exception, which the caller would see as a 500 (BUG-20261205-61). Anyone can encrypt for the recipient, whose key is
 * public, so what comes out of the decryption is as untrusted as what goes in.
 */
class MalformedTokenTest {

    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
    private static final String ISSUER = "https://issuer.vidocq.dev";
    private static final String HEADER = "{\"alg\":\"RSA-OAEP-256\",\"enc\":\"A256GCM\",\"cty\":\"JWT\"}";
    private static final int ENCRYPTED_KEY = 1;

    private static KeyPair issuer;
    private static KeyPair recipient;
    private static String signed;
    private static DefaultJwtValidator validator;

    @BeforeAll
    static void keys() throws Exception {
        issuer = TestJwts.rsaKeyPair();
        recipient = TestJwts.rsaKeyPair();
        var claims = Json.createObjectBuilder()
                .add("iss", ISSUER).add("sub", "ada").add("exp", NOW.getEpochSecond() + 60).build();
        signed = TestJwts.sign(TestJwts.header(SignatureAlgorithm.RS256, null), claims, issuer.getPrivate(),
                SignatureAlgorithm.RS256);
        validator = new DefaultJwtValidator(new ConfiguredKeyResolver(issuer.getPublic()), JwtConfig.forIssuer(ISSUER),
                Clock.fixed(NOW, ZoneOffset.UTC), new JweDecryptor(recipient.getPrivate()));
    }

    private static String refusal(String token) {
        return assertThrows(JwtValidationException.class, () -> validator.validate(token)).getMessage();
    }

    /** A valid encrypted token, with one of its five parts replaced. */
    private static String encryptedWith(int part, String value) throws Exception {
        String[] parts = TestJwe.encrypt(signed, recipient.getPublic()).split("\\.", -1);
        parts[part] = value;
        return String.join(".", parts);
    }

    @ParameterizedTest
    @CsvSource({"1, encrypted key", "2, initialization vector", "3, ciphertext", "4, authentication tag"})
    void aPartThatIsNoBase64UrlIsNamed(int part, String name) throws Exception {
        for (String malformed : new String[] {"*", "A", "AAAA=A", "\u00e9\u00e9"}) {
            String message = refusal(encryptedWith(part, malformed));
            assertEquals("invalid base64url in JWE " + name, message, malformed);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void anEmptyPartIsRefused(int part) throws Exception {
        assertTrue(refusal(encryptedWith(part, "")).contains("JWE"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 16, 31, 33})
    void aContentKeyThatIsNotOfA256GcmIsRefused(int length) throws Exception {
        String wrapped = TestJwe.wrap(new byte[length], recipient.getPublic(), true);

        assertEquals("JWE content key of " + length + " bytes, A256GCM takes 32",
                refusal(encryptedWith(ENCRYPTED_KEY, wrapped)));
    }

    /** The JCA decrypts both: the algorithm of the header is A256GCM, with its key and its vector (RFC 7518, 5.3). */
    @Test
    void aTokenEncryptedWithAnotherKeyOrVectorLengthIsRefused() throws Exception {
        String key128 = TestJwe.encrypt(signed, recipient.getPublic(), HEADER, true, 16, 12);
        String iv128 = TestJwe.encrypt(signed, recipient.getPublic(), HEADER, true, 32, 16);

        assertEquals("JWE content key of 16 bytes, A256GCM takes 32", refusal(key128));
        assertEquals("JWE initialization vector of 16 bytes, A256GCM takes 12", refusal(iv128));
        assertEquals("ada", validator.validate(TestJwe.encrypt(signed, recipient.getPublic())).getSubject());
    }

    /** Part of the tag moved to the end of the ciphertext: the same bytes once joined, but not the same token. */
    @Test
    void aTagOfAnotherLengthIsRefused() throws Exception {
        String[] parts = TestJwe.encrypt(signed, recipient.getPublic()).split("\\.", -1);
        byte[] tag = Base64.getUrlDecoder().decode(parts[4]);
        byte[] text = Base64.getUrlDecoder().decode(parts[3]);
        byte[] longer = Arrays.copyOf(text, text.length + 4);
        System.arraycopy(tag, 0, longer, text.length, 4);
        Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
        parts[3] = base64.encodeToString(longer);
        parts[4] = base64.encodeToString(Arrays.copyOfRange(tag, 4, 16));

        assertEquals("JWE authentication tag of 12 bytes, A256GCM takes 16", refusal(String.join(".", parts)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "null", "1", "{", "{\"alg\":1}", "{\"alg\":null}", "{\"alg\":\"none\"}",
            "{\"alg\":\"dir\",\"enc\":\"A256GCM\",\"cty\":\"JWT\"}",
            "{\"alg\":\"RSA-OAEP-256\",\"enc\":\"A1\",\"cty\":\"JWT\"}",
            "{\"alg\":\"RSA-OAEP-256\",\"enc\":{},\"cty\":\"JWT\"}"})
    void aHeaderThatNamesNoSupportedAlgorithmIsRefused(String header) throws Exception {
        refusal(TestJwe.encrypt(signed, recipient.getPublic(), header, true));
        refusal(base64(header) + "." + base64("{}") + ".AAAA");
        refusal(TestJwe.encrypt(base64(header) + "." + base64("{}") + ".AAAA", recipient.getPublic()));
    }

    /** Far deeper than the header of a request can hold: the parser must not run out of stack. */
    @Test
    void aDeeplyNestedHeaderIsRefused() {
        String deep = "{\"a\":" + "[".repeat(200_000) + "]".repeat(200_000) + "}";

        refusal(base64(deep) + "." + base64("{}") + ".AAAA");
        refusal(base64("{\"alg\":\"RS256\"}") + "." + base64(deep) + ".AAAA");
        refusal(base64(deep) + ".AAAA.AAAA.AAAA.AAAA");
    }

    @Test
    void whatComesOutOfTheDecryptionIsRefusedLikeAnyToken() throws Exception {
        for (String nested : new String[] {"", "a.b", "a.b.c.d.e", "*.*.*", signed + "x.y"}) {
            refusal(TestJwe.encrypt(nested, recipient.getPublic()));
        }
    }

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}

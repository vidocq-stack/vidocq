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
import io.vidocq.microprofile.cervantes.api.KeyResolver;
import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validation engine tests (MicroProfile JWT 2.2 §2; RFC 7515/7519).
 * Fixed clock to make {@code exp}/{@code nbf} deterministic.
 */
class DefaultJwtValidatorTest {

    private static final Instant NOW = Instant.parse("2026-05-26T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ISS = "https://issuer.vidocq.dev";
    private static final String AUD = "cervantes-tests";

    private static KeyPair rsa;
    private static KeyPair ec;

    @BeforeAll
    static void generateKeys() throws Exception {
        rsa = TestJwts.rsaKeyPair();
        ec = TestJwts.ecKeyPair("secp256r1"); //P-256 → ES256
    }

    // --- helpers -----------------------------------------------------------

    private static JsonObjectBuilder baseClaims() {
        return Json.createObjectBuilder()
                .add("iss", ISS)
                .add("aud", AUD)
                .add("sub", "1234567890")
                .add("upn", "alice@vidocq.dev")
                .add("jti", "token-id-1")
                .add("iat", NOW.getEpochSecond() - 60)
                .add("exp", NOW.getEpochSecond() + 3600)
                .add("groups", Json.createArrayBuilder().add("admin").add("user"));
    }

    private static DefaultJwtValidator rsaValidator() {
        return new DefaultJwtValidator(
                new ConfiguredKeyResolver(rsa.getPublic()),
                JwtConfig.of(ISS, Set.of(AUD)),
                CLOCK);
    }

    private static String rsaToken(JsonObject claims) throws Exception {
        return TestJwts.sign(TestJwts.header(SignatureAlgorithm.RS256, null), claims, rsa.getPrivate(),
                SignatureAlgorithm.RS256);
    }

    // --- tokens valides ----------------------------------------------------

    @Test
    void validRsaToken_isAcceptedAndExposesClaims() throws Exception {
        JsonWebToken jwt = rsaValidator().validate(rsaToken(baseClaims().build()));

        assertEquals("1234567890", jwt.getSubject());
        assertEquals("alice@vidocq.dev", jwt.getName()); // upn prioritaire
        assertEquals(ISS, jwt.getIssuer());
        assertEquals(Set.of("admin", "user"), jwt.getGroups());
        assertEquals(NOW.getEpochSecond() + 3600, jwt.getExpirationTime());
        assertTrue(jwt.getAudience().contains(AUD));
        assertNotNull(jwt.getRawToken());
    }

    @Test
    void validEcToken_isAccepted() throws Exception {
        //ES256: Transcodes JOSE R
        String token = TestJwts.sign(
                TestJwts.header(SignatureAlgorithm.ES256, "k1"),
                baseClaims().build(),
                ec.getPrivate(),
                SignatureAlgorithm.ES256);

        DefaultJwtValidator validator = new DefaultJwtValidator(
                new ConfiguredKeyResolver(ec.getPublic()),
                JwtConfig.of(ISS, Set.of(AUD)),
                CLOCK);

        JsonWebToken jwt = validator.validate(token);
        assertEquals("1234567890", jwt.getSubject());
    }

    @Test
    void clockSkew_toleratesRecentlyExpiredToken() throws Exception {
        //exp 30 s in the past, default skew 60 s → still accepted
        String token = rsaToken(baseClaims().add("exp", NOW.getEpochSecond() - 30).build());
        assertNotNull(rsaValidator().validate(token));
    }

    // --- rejets ------------------------------------------------------------

    @Test
    void expiredToken_isRejected() throws Exception {
        String token = rsaToken(baseClaims().add("exp", NOW.getEpochSecond() - 3600).build());
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void notYetValidToken_isRejected() throws Exception {
        String token = rsaToken(baseClaims().add("nbf", NOW.getEpochSecond() + 3600).build());
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void tamperedSignature_isRejected() throws Exception {
        //signed with OTHER rsa key → signature does not check with expected key
        KeyPair other = TestJwts.rsaKeyPair();
        String token = TestJwts.sign(TestJwts.header(SignatureAlgorithm.RS256, null),
                baseClaims().build(), other.getPrivate(), SignatureAlgorithm.RS256);
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void wrongIssuer_isRejected() throws Exception {
        String token = rsaToken(baseClaims().add("iss", "https://evil.example").build());
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void wrongAudience_isRejected() throws Exception {
        String token = rsaToken(baseClaims().add("aud", "some-other-service").build());
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void missingExpiration_isRejectedWhenRequired() {
        JsonObjectBuilder b = baseClaims();
        JsonObject withoutExp = Json.createObjectBuilder(b.build()).remove("exp").build();
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(rsaToken(withoutExp)));
    }

    @Test
    void malformedToken_isRejected() {
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate("not-a-jwt"));
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate("only.two"));
    }

    @Test
    void unsupportedAlgorithm_isRejected() {
        //alg "none" (unsigned token) must be refused
        String h = TestJwts.B64URL.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String p = TestJwts.B64URL.encodeToString("{\"sub\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        String token = h + "." + p + "."; // empty signature
        assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
    }

    @Test
    void issuerNotChecked_whenNotConfigured() throws Exception {
        // config without an issuer: the token's iss is ignored
        DefaultJwtValidator validator = new DefaultJwtValidator(
                new ConfiguredKeyResolver(rsa.getPublic()),
                new JwtConfig(Optional.empty(), Set.of(), Duration.ofSeconds(60), true, Optional.empty(), false, Optional.empty()),
                CLOCK);
        String token = rsaToken(baseClaims().add("iss", "https://whatever").build());
        assertNotNull(validator.validate(token));
    }

    private static String signedWith(KeyPair pair, SignatureAlgorithm alg) throws Exception {
        return TestJwts.sign(TestJwts.header(alg, null), baseClaims().build(), pair.getPrivate(), alg);
    }

    @Test
    void acceptsEs256AndRs256WhenNoAlgorithmConfigured() throws Exception {
        JwtConfig config = new JwtConfig(Optional.of(ISS), Set.of(AUD), Duration.ofSeconds(60),
                true, Optional.empty(), false, Optional.empty());
        KeyResolver both = (kid, alg) -> Optional.of(
                alg.family() == SignatureAlgorithm.Family.EC ? ec.getPublic() : rsa.getPublic());
        DefaultJwtValidator validator = new DefaultJwtValidator(both, config, CLOCK, null);

        assertNotNull(validator.validate(signedWith(rsa, SignatureAlgorithm.RS256)));
        assertNotNull(validator.validate(signedWith(ec, SignatureAlgorithm.ES256)));
    }

    @Test
    void rejectsTokenWhoseAlgorithmFamilyDiffersFromConfiguredOne() {
        JwtConfig config = new JwtConfig(Optional.of(ISS), Set.of(AUD), Duration.ofSeconds(60),
                true, Optional.empty(), false, Optional.of(SignatureAlgorithm.ES256));
        KeyResolver rsaOnly = (kid, alg) -> Optional.of(rsa.getPublic());
        DefaultJwtValidator validator = new DefaultJwtValidator(rsaOnly, config, CLOCK, null);

        JwtValidationException ex = assertThrows(JwtValidationException.class,
                () -> validator.validate(signedWith(rsa, SignatureAlgorithm.RS256)));
        assertTrue(ex.getMessage().contains("ES256"));
    }

    private static DefaultJwtValidator validatorRequiring(SignatureAlgorithm required, KeyPair pair) {
        JwtConfig config = new JwtConfig(Optional.of(ISS), Set.of(AUD), Duration.ofSeconds(60),
                true, Optional.empty(), false, Optional.ofNullable(required));
        return new DefaultJwtValidator((kid, alg) -> Optional.of(pair.getPublic()), config, CLOCK, null);
    }

    /** A configured algorithm is the only one accepted: a key of the right family signs with another hash too. */
    @Test
    void rejectsSameFamilyAlgorithmDifferentFromConfiguredOne() {
        DefaultJwtValidator validator = validatorRequiring(SignatureAlgorithm.RS256, rsa);

        for (SignatureAlgorithm other : new SignatureAlgorithm[] {SignatureAlgorithm.RS384, SignatureAlgorithm.RS512}) {
            JwtValidationException ex = assertThrows(JwtValidationException.class,
                    () -> validator.validate(signedWith(rsa, other)), other.name());
            assertTrue(ex.getMessage().contains(other.name()) && ex.getMessage().contains("RS256"), ex.getMessage());
        }
        JwtValidationException ex = assertThrows(JwtValidationException.class,
                () -> validatorRequiring(SignatureAlgorithm.ES256, ec)
                        .validate(signedWith(ec, SignatureAlgorithm.ES384)));
        assertTrue(ex.getMessage().contains("ES384") && ex.getMessage().contains("ES256"), ex.getMessage());
    }

    @Test
    void acceptsTheConfiguredAlgorithmBeyondTheDefaultOnes() throws Exception {
        assertNotNull(validatorRequiring(SignatureAlgorithm.RS512, rsa)
                .validate(signedWith(rsa, SignatureAlgorithm.RS512)));
        KeyPair p521 = TestJwts.ecKeyPair("secp521r1");
        assertNotNull(validatorRequiring(SignatureAlgorithm.ES512, p521)
                .validate(signedWith(p521, SignatureAlgorithm.ES512)));
        assertThrows(JwtValidationException.class, () -> validatorRequiring(SignatureAlgorithm.RS512, rsa)
                .validate(signedWith(rsa, SignatureAlgorithm.RS256)));
    }

    /** MP JWT 2.2: with {@code mp.jwt.verify.publickey.algorithm} unset, RS256 and ES256 are accepted, no other. */
    @Test
    void acceptsOnlyRs256AndEs256WhenNoAlgorithmConfigured() throws Exception {
        KeyPair p384 = TestJwts.ecKeyPair("secp384r1");
        KeyPair p521 = TestJwts.ecKeyPair("secp521r1");
        assertNotNull(validatorRequiring(null, rsa).validate(signedWith(rsa, SignatureAlgorithm.RS256)));
        assertNotNull(validatorRequiring(null, ec).validate(signedWith(ec, SignatureAlgorithm.ES256)));

        record Case(SignatureAlgorithm alg, KeyPair pair) { }
        for (Case c : new Case[] {new Case(SignatureAlgorithm.RS384, rsa), new Case(SignatureAlgorithm.RS512, rsa),
                new Case(SignatureAlgorithm.ES384, p384), new Case(SignatureAlgorithm.ES512, p521)}) {
            JwtValidationException ex = assertThrows(JwtValidationException.class,
                    () -> validatorRequiring(null, c.pair()).validate(signedWith(c.pair(), c.alg())), c.alg().name());
            assertTrue(ex.getMessage().contains(c.alg().name())
                    && ex.getMessage().contains("mp.jwt.verify.publickey.algorithm"), ex.getMessage());
        }
    }

    /** No extension is understood here, so a header that makes one critical is refused (RFC 7515, 4.1.11). */
    @Test
    void aCriticalExtensionIsRefused() throws Exception {
        JsonObject header = Json.createObjectBuilder()
                .add("alg", "RS256").add("crit", Json.createArrayBuilder().add("x")).add("x", 1).build();
        String token = TestJwts.sign(header, baseClaims().build(), rsa.getPrivate(), SignatureAlgorithm.RS256);

        JwtValidationException refusal =
                assertThrows(JwtValidationException.class, () -> rsaValidator().validate(token));
        assertTrue(refusal.getMessage().contains("crit"), refusal.getMessage());
    }
}

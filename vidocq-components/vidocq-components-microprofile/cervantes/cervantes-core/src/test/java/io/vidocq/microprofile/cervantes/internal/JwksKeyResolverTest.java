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
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JWKS key resolution tests (MicroProfile JWT 2.2 §9; RFC 7517): validation
 * end-to-end, cache, rotation by {@code kid}, unknown kid, ec key.
 */
class JwksKeyResolverTest {

    private static final Instant NOW = Instant.parse("2026-05-26T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ISS = "https://issuer.vidocq.dev";

    private static KeyPair rsaA;
    private static KeyPair rsaB;
    private static KeyPair ec;

    @BeforeAll
    static void keys() throws Exception {
        rsaA = TestJwts.rsaKeyPair();
        rsaB = TestJwts.rsaKeyPair();
        ec = TestJwts.ecKeyPair("secp256r1");
    }

    private static JsonObject claims() {
        return Json.createObjectBuilder()
                .add("iss", ISS)
                .add("sub", "u-1")
                .add("exp", NOW.getEpochSecond() + 3600)
                .build();
    }

    private static String token(String kid, KeyPair kp, SignatureAlgorithm alg) throws Exception {
        return TestJwts.sign(TestJwts.header(alg, kid), claims(), kp.getPrivate(), alg);
    }

    private static DefaultJwtValidator validator(io.vidocq.microprofile.cervantes.api.KeyResolver resolver) {
        return new DefaultJwtValidator(resolver, JwtConfig.forIssuer(ISS), CLOCK);
    }

    @Test
    void validatesTokenWhoseKeyIsInTheJwks() throws Exception {
        byte[] jwks = TestJwks.jwksJson("rsa-a", rsaA.getPublic());
        JwksKeyResolver resolver = new JwksKeyResolver(() -> jwks);

        JsonWebToken jwt = validator(resolver).validate(token("rsa-a", rsaA, SignatureAlgorithm.RS256));
        assertEquals("u-1", jwt.getSubject());
    }

    @Test
    void resolvesEcKeyFromJwks() throws Exception {
        byte[] jwks = TestJwks.jwksJson("ec-1", ec.getPublic());
        JwksKeyResolver resolver = new JwksKeyResolver(() -> jwks);

        JsonWebToken jwt = validator(resolver).validate(token("ec-1", ec, SignatureAlgorithm.ES256));
        assertEquals("u-1", jwt.getSubject());
    }

    @Test
    void cachesWithinRefreshInterval() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        byte[] jwks = TestJwks.jwksJson("rsa-a", rsaA.getPublic());
        JwksSource counting = () -> {
            fetches.incrementAndGet();
            return jwks;
        };
        JwksKeyResolver resolver = new JwksKeyResolver(
                counting, Duration.ofMinutes(5), Duration.ofSeconds(15), CLOCK);

        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
        assertEquals(1, fetches.get(), "known kid within TTL must not re-fetch");
    }

    @Test
    void refreshesOnUnknownKid_pickingUpRotatedKey() throws Exception {
        //Mutable source: first only key A, then A + B (rotation).
        Map<String, PublicKey> set = new LinkedHashMap<>();
        set.put("rsa-a", rsaA.getPublic());
        AtomicReference<byte[]> body = new AtomicReference<>(TestJwks.jwksJson(set));
        JwksSource mutable = body::get;

        //minRefreshInterval = 0 → An unknown kid immediately triggers a refresh.
        JwksKeyResolver resolver = new JwksKeyResolver(
                mutable, Duration.ofMinutes(5), Duration.ZERO, CLOCK);

        //kid b absent from set → not found
        assertEquals(Optional.empty(), resolver.resolve("rsa-b", SignatureAlgorithm.RS256));

        //rotation: the new key B is published
        set.put("rsa-b", rsaB.getPublic());
        body.set(TestJwks.jwksJson(set));

        assertTrue(resolver.resolve("rsa-b", SignatureAlgorithm.RS256).isPresent(),
                "unknown kid must trigger a refresh that discovers the rotated key");
    }

    @Test
    void keepsStaleSnapshotWhenRefreshFails() throws Exception {
        AtomicReference<JwksSource> delegate =
                new AtomicReference<>(() -> TestJwks.jwksJson("rsa-a", rsaA.getPublic()));
        JwksSource flaky = () -> delegate.get().fetch();
        JwksKeyResolver resolver = new JwksKeyResolver(
                flaky, Duration.ZERO, Duration.ZERO, CLOCK); //TTL 0 → refresh every call

        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());

        // the source goes down: the previous snapshot must be kept
        delegate.set(() -> { throw new JwtValidationException("network down"); });
        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent(),
                "a transient fetch failure must fall back to the cached snapshot");
    }

    @Test
    void propagatesFailureOnInitialLoad() {
        JwksKeyResolver resolver = new JwksKeyResolver(() -> {
            throw new JwtValidationException("unreachable");
        });
        assertThrows(JwtValidationException.class,
                () -> resolver.resolve("any", SignatureAlgorithm.RS256));
    }

    @Test
    void usesSingleKeyWhenTokenHasNoKid() throws Exception {
        byte[] jwks = TestJwks.jwksJson("rsa-a", rsaA.getPublic());
        JwksKeyResolver resolver = new JwksKeyResolver(() -> jwks);

        //kid null + single key set → key used
        Optional<PublicKey> key = resolver.resolve(null, SignatureAlgorithm.RS256);
        assertNotNull(key.orElse(null));
    }

    @Test
    void mixedRsaAndEcJwksYieldsTheRightKeyPerAlgorithm() throws Exception {
        Map<String, PublicKey> set = new LinkedHashMap<>();
        set.put("rskey", rsaA.getPublic());
        set.put("eckey", ec.getPublic());
        byte[] jwks = TestJwks.jwksJson(set);
        DefaultJwtValidator validator = validator(new JwksKeyResolver(() -> jwks));

        assertEquals("u-1", validator.validate(token("rskey", rsaA, SignatureAlgorithm.RS256)).getSubject());
        assertEquals("u-1", validator.validate(token("eckey", ec, SignatureAlgorithm.ES256)).getSubject());
    }

    /** A clock the test moves by hand. */
    private static final class MovableClock extends Clock {
        private volatile Instant now = NOW;

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aStalledRefresh_doesNotFreezeTheOtherRequests() throws Exception {
        byte[] jwks = TestJwks.jwksJson("rsa-a", rsaA.getPublic());
        MovableClock clock = new MovableClock();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger fetches = new AtomicInteger();
        JwksSource source = () -> {
            if (fetches.incrementAndGet() == 1) {
                return jwks;
            }
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return jwks;
        };
        JwksKeyResolver resolver = new JwksKeyResolver(source, Duration.ofMinutes(5), Duration.ofSeconds(15), clock);
        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
        clock.advance(Duration.ofMinutes(6));

        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var refresher = executor.submit(() -> resolver.resolve("rsa-a", SignatureAlgorithm.RS256));
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var other = executor.submit(() -> resolver.resolve("rsa-a", SignatureAlgorithm.RS256));
            try {
                assertTrue(other.get(5, java.util.concurrent.TimeUnit.SECONDS).isPresent(),
                        "a request must be served from the old snapshot while another one refreshes");
            } finally {
                release.countDown();
            }
            assertTrue(refresher.get(5, java.util.concurrent.TimeUnit.SECONDS).isPresent());
        }
        assertEquals(2, fetches.get(), "a single request refreshes");
    }

    @Test
    void aFailedRefresh_isNotRetriedByEveryRequest() throws Exception {
        byte[] jwks = TestJwks.jwksJson("rsa-a", rsaA.getPublic());
        MovableClock clock = new MovableClock();
        AtomicInteger fetches = new AtomicInteger();
        JwksSource source = () -> {
            if (fetches.incrementAndGet() == 1) {
                return jwks;
            }
            throw new JwtValidationException("down");
        };
        JwksKeyResolver resolver = new JwksKeyResolver(source, Duration.ofMinutes(5), Duration.ofSeconds(15), clock);
        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
        clock.advance(Duration.ofMinutes(6));

        for (int i = 0; i < 10; i++) {
            assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
            assertTrue(resolver.resolve("unknown", SignatureAlgorithm.RS256).isEmpty());
        }
        assertEquals(2, fetches.get(), "one attempt, then the old snapshot serves during the backoff");

        clock.advance(Duration.ofSeconds(16));
        assertTrue(resolver.resolve("rsa-a", SignatureAlgorithm.RS256).isPresent());
        assertEquals(3, fetches.get(), "the backoff over, a new attempt is made");
    }

    @Test
    void aFailedFirstLoad_isNotRetriedByEveryRequest() {
        MovableClock clock = new MovableClock();
        AtomicInteger fetches = new AtomicInteger();
        JwksSource source = () -> {
            fetches.incrementAndGet();
            throw new JwtValidationException("down");
        };
        JwksKeyResolver resolver = new JwksKeyResolver(source, Duration.ofMinutes(5), Duration.ofSeconds(15), clock);
        for (int i = 0; i < 5; i++) {
            assertThrows(JwtValidationException.class, () -> resolver.resolve("a", SignatureAlgorithm.RS256));
        }
        assertEquals(1, fetches.get());
        clock.advance(Duration.ofSeconds(16));
        assertThrows(JwtValidationException.class, () -> resolver.resolve("a", SignatureAlgorithm.RS256));
        assertEquals(2, fetches.get());
    }

    @Test
    void aClockThatStepsBackwards_doesNotExtendTheBackoff() {
        MovableClock clock = new MovableClock();
        AtomicInteger fetches = new AtomicInteger();
        JwksSource source = () -> {
            fetches.incrementAndGet();
            throw new JwtValidationException("down");
        };
        JwksKeyResolver resolver = new JwksKeyResolver(source, Duration.ofMinutes(5), Duration.ofSeconds(15), clock);
        assertThrows(JwtValidationException.class, () -> resolver.resolve("a", SignatureAlgorithm.RS256));
        clock.advance(Duration.ofHours(-1));
        assertThrows(JwtValidationException.class, () -> resolver.resolve("a", SignatureAlgorithm.RS256));
        assertEquals(2, fetches.get(), "a negative elapsed time ends the backoff");
    }
}

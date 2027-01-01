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

import io.vidocq.microprofile.cervantes.api.SignatureAlgorithm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An RSA verification key shorter than 2048 bits is still accepted (MP JWT 2.x requires 1024-bit keys), but it is
 * said once, at {@code WARNING}, with its size and never its material.
 */
class WeakRsaKeyWarningTest {

    /** The keys said are a static set: a test starts, and leaves, with none. */
    @BeforeEach
    @AfterEach
    void forgetTheKeysSaid() {
        WeakRsaKeys.forgetWarned();
    }

    private static KeyPair rsa(int bits) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(bits);
        return g.generateKeyPair();
    }

    private static String pem(PublicKey key) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(key.getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }

    private static void assertNoKeyMaterial(String message, PublicKey key) {
        RSAPublicKey rsaKey = (RSAPublicKey) key;
        String encoded = Base64.getEncoder().encodeToString(key.getEncoded());
        String n = Base64.getUrlEncoder().withoutPadding().encodeToString(rsaKey.getModulus().toByteArray());
        assertFalse(message.contains(encoded.substring(40, 72)), message);
        assertFalse(message.contains(n.substring(8, 40)), message);
        assertFalse(message.contains(rsaKey.getModulus().toString().substring(0, 24)), message);
    }

    @Test
    void aWeakPemKeyIsAcceptedAndWarnedOnce() throws Exception {
        PublicKey key = rsa(1024).getPublic();
        try (CapturedLog log = new CapturedLog()) {
            assertInstanceOf(RSAPublicKey.class, PemKeys.fromPem(pem(key)));
            assertInstanceOf(RSAPublicKey.class, PemKeys.fromPem(pem(key), SignatureAlgorithm.Family.RSA));

            List<String> warnings = log.warnings();
            assertEquals(1, warnings.size(), warnings.toString());
            String message = warnings.getFirst();
            assertTrue(message.contains("1024 bits") && message.contains("2048"), message);
            assertNoKeyMaterial(message, key);
        }
    }

    @Test
    void aWeakJwksKeyIsAcceptedAndWarnedOnce() throws Exception {
        PublicKey key = rsa(1024).getPublic();
        try (CapturedLog log = new CapturedLog()) {
            byte[] jwks = TestJwks.jwksJson("weak", key);
            assertEquals(key, JwkParser.parse(jwks).byKid().get("weak"));
            JwkParser.parse(jwks); // the same key read again, as a JWKS refresh does

            List<String> warnings = log.warnings();
            assertEquals(1, warnings.size(), warnings.toString());
            String message = warnings.getFirst();
            assertTrue(message.contains("1024 bits") && message.contains("2048"), message);
            assertNoKeyMaterial(message, key);
        }
    }

    @Test
    void aKeyOf2048BitsOrAnEcKeyIsNotWarned() throws Exception {
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(new ECGenParameterSpec("secp256r1"));
        try (CapturedLog log = new CapturedLog()) {
            PemKeys.fromPem(pem(rsa(2048).getPublic()));
            JwkParser.parse(TestJwks.jwksJson("strong", rsa(2048).getPublic()));
            PemKeys.fromPem(pem(ec.generateKeyPair().getPublic()));

            assertEquals(List.of(), log.warnings());
        }
    }

    @Test
    void manyDistinctWeakKeysAreNotAllKeptNorAllWarned() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(512);
        try (CapturedLog log = new CapturedLog()) {
            for (int i = 0; i < 300; i++) {
                WeakRsaKeys.check(generator.generateKeyPair().getPublic(), "a JWK Set");
            }
            // The keys already said are bounded, and one line says that the others are not listed.
            assertTrue(log.warnings().size() <= WeakRsaKeys.MAX_WARNED + 1, log.warnings().size() + " warnings");
            assertTrue(log.warnings().stream().anyMatch(m -> m.contains("no more")), log.warnings().toString());
        }
    }

    /** The records the key-size logger receives while it is open. */
    private static final class CapturedLog extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(WeakRsaKeys.class.getName());
        private final Level level = logger.getLevel();
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        CapturedLog() {
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        List<String> warnings() {
            return records.stream().filter(r -> Level.WARNING.equals(r.getLevel())).map(LogRecord::getMessage).toList();
        }

        @Override
        public void publish(LogRecord logRecord) {
            records.add(logRecord);
        }

        @Override
        public void flush() {
            // kept in memory
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(level);
        }
    }
}

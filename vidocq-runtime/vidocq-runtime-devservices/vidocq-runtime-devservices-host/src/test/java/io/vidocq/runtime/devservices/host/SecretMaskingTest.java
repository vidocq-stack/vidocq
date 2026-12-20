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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretMaskingTest {

    @ParameterizedTest
    @ValueSource(strings = {"vidocq.pool.password", "vidocq.pool.audit.password", "a.passwd", "a.pwd", "a.secret",
            "a.token", "mp.jwt.verify.publickey", "a.credentials", "a.credential", "a.apikey", "a.api-key",
            "a.private-key", "a.adminPassword", "A.PASSWORD"})
    void aKeyNamingASecretIsSecret(String key) {
        assertTrue(SecretMasking.isSecret(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"vidocq.pool.url", "vidocq.pool.username", "mp.jwt.verify.issuer", "a.keystore-type",
            "a.passwords-policy"})
    void otherKeysAreNot(String key) {
        assertFalse(SecretMasking.isSecret(key));
    }

    /** A property holds a secret when its key names one, or when its value carries credentials (BUG-20261219-54). */
    @Test
    void aPropertyHoldsASecretByItsKeyOrByTheCredentialsOfItsValue() {
        assertTrue(SecretMasking.holdsSecret("vidocq.pool.password", "s3cret"));
        assertTrue(SecretMasking.holdsSecret("vidocq.pool.url", "jdbc:postgresql://bob:hunter2@localhost:5432/dev"));
        assertFalse(SecretMasking.holdsSecret("vidocq.pool.url", "jdbc:postgresql://localhost:5432/dev"));
        assertFalse(SecretMasking.holdsSecret("vidocq.pool.url", null));
    }

    @Test
    void aUrlLosesItsCredentials() {
        assertEquals("jdbc:postgresql://***@localhost:5432/app",
                SecretMasking.withoutCredentials("jdbc:postgresql://app:s3cret@localhost:5432/app"));
        assertEquals("jdbc:postgresql://h/db?user=u&password=***&ssl=true",
                SecretMasking.withoutCredentials("jdbc:postgresql://h/db?user=u&password=p&ssl=true"));
        assertEquals("plain value", SecretMasking.withoutCredentials("plain value"));
        assertNull(SecretMasking.withoutCredentials(null));
    }

    @Test
    void anOracleUrlAndAPasswordHoldingASlashLoseTheirCredentials() {
        assertEquals("jdbc:oracle:thin:***@localhost:1521/FREEPDB1",
                SecretMasking.withoutCredentials("jdbc:oracle:thin:app/s3cr/et@localhost:1521/FREEPDB1"));
        assertEquals("jdbc:postgresql://***@localhost:5432/app",
                SecretMasking.withoutCredentials("jdbc:postgresql://app:Xy7/Qp4==@localhost:5432/app"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"otel.exporter.otlp.headers", "otel.exporter.otlp.traces.headers",
            "OTEL_EXPORTER_OTLP_HEADERS", "OTEL_EXPORTER_OTLP_LOGS_HEADERS"})
    void theOtlpHeadersAreSecret(String key) {
        assertTrue(SecretMasking.isSecret(key), key);
        assertEquals(key + "=***", SecretMasking.withoutCredentials(key + "=Authorization=Bearer abc"));
    }

    /**
     * Query-parameter masking must use the very same rule as {@link SecretMasking#isSecret(String)} — any
     * parameter name that rule flags is masked, not only the fixed handful the old pattern hard-coded.
     */
    @ParameterizedTest
    @ValueSource(strings = {"sslpassword", "client_secret", "access_token", "private-key", "sslkey", "PASSWORD"})
    void everySecretQueryParameterNameIsMaskedByTheKeyRule(String name) {
        String masked = SecretMasking.withoutCredentials("jdbc:postgresql://h/db?" + name + "=x");
        assertEquals("jdbc:postgresql://h/db?" + name + "=***", masked, masked);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "ssl", "sslmode"})
    void aNonSecretQueryParameterIsLeftUntouched(String name) {
        String value = "jdbc:postgresql://h/db?" + name + "=kept";
        assertEquals(value, SecretMasking.withoutCredentials(value));
    }

    @Test
    void aUrlMixingSecretAndNonSecretParamsInSeveralPositionsMasksOnlyTheSecretOnes() {
        String url = "jdbc:postgresql://h/db?sslpassword=x&user=u&client_secret=y&ssl=true&access_token=z"
                + "&sslmode=require;private-key=w";
        String expected = "jdbc:postgresql://h/db?sslpassword=***&user=u&client_secret=***&ssl=true&access_token=***"
                + "&sslmode=require;private-key=***";
        assertEquals(expected, SecretMasking.withoutCredentials(url));
    }

    /**
     * {@code Matcher.replaceAll(Function)} feeds the function's returned string straight into
     * {@code appendReplacement}, which treats an un-quoted {@code $} or {@code \} as a group reference or an
     * escape. A non-secret parameter's value is echoed verbatim on the pass-through branch and must never be
     * read that way — it is data, not a replacement template. Each input here must come back unchanged but for
     * {@code password=z} becoming {@code password=***}, and must never throw.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "user=abc$def&password=z",
            "user=abc\\&password=z",
            "user=$0xyz&password=z",
            "user=a\\1b&password=z"})
    void aNonSecretValueWithRegexMetacharactersIsNeverInterpretedAsAReplacementTemplate(String query) {
        String url = "jdbc:postgresql://h/db?" + query;
        String expected = url.replace("password=z", "password=***");
        assertEquals(expected, SecretMasking.withoutCredentials(url), url);
    }

    @Test
    void aSecretValueHoldingASeparatorOfTheOtherStyleIsMaskedWhole() {
        assertEquals("jdbc:sqlserver://db;user=sa;password=***;encrypt=true",
                SecretMasking.withoutCredentials("jdbc:sqlserver://db;user=sa;password=Qx7&Wv9;encrypt=true"));
        assertEquals("jdbc:postgresql://h/db?password=***&ssl=true",
                SecretMasking.withoutCredentials("jdbc:postgresql://h/db?password=a;b#c d&e&ssl=true"));
        assertEquals("jdbc:h2:mem:x;PWD=***", SecretMasking.withoutCredentials("jdbc:h2:mem:x;PWD=a;b"));
        assertEquals("jdbc:postgresql://h/db?sslkey=***&ssl=true",
                SecretMasking.withoutCredentials("jdbc:postgresql://h/db?sslkey=a?b&ssl=true"));
    }

    @Test
    void jsonMembersHeadersAndOptionsAreMaskedToo() {
        assertEquals("{\"user\":\"u\",\"db.password\":\"***\"}",
                SecretMasking.withoutCredentials("{\"user\":\"u\",\"db.password\":\"hunter2\"}"));
        assertEquals("Authorization: Bearer ***", SecretMasking.withoutCredentials("Authorization: Bearer abc.def"));
        assertEquals("--db-password *** --port 1", SecretMasking.withoutCredentials("--db-password xyz --port 1"));
        assertEquals("?api_key=***&a=1", SecretMasking.withoutCredentials("?api_key=abc&a=1"));
        assertEquals("passage=1 bypass=2 compass=3 keyboard=4",
                SecretMasking.withoutCredentials("passage=1 bypass=2 compass=3 keyboard=4"));
    }

    @Test
    void aHostileValueIsMaskedInLinearTime() {
        for (String shape : new String[] {"&b", "&&", "?password=a&b=c", "%41", "=", ";", "{", "}",
                "a", "a:", "//a", "@", "/", ":", "a://b"}) {
            long small = fastest(() -> SecretMasking.withoutCredentials("?password=a" + shape.repeat(4_000)));
            long large = fastest(() -> SecretMasking.withoutCredentials("?password=a" + shape.repeat(16_000)));
            assertTrue(large < 10 * small + 50_000_000L, shape + ": " + small + " ns, then " + large + " ns");
        }
    }

    private static long fastest(Runnable masking) {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            long start = System.nanoTime();
            masking.run();
            best = Math.min(best, System.nanoTime() - start);
        }
        return best;
    }

    @Test
    void aSecretParameterNameContainingADollarStaysMaskedWithoutThrowing() {
        assertEquals("jdbc:postgresql://h/db?to$password=***",
                SecretMasking.withoutCredentials("jdbc:postgresql://h/db?to$password=z"));
    }
}

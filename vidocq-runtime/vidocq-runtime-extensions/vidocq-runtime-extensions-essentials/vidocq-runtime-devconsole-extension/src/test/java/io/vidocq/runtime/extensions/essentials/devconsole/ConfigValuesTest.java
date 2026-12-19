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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.runtime.spi.report.LaunchMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the {@code config} panel may show of a configured value: nothing outside a dev launch, {@code configured} for
 * a key that names a secret, and a URL without its credentials.
 */
class ConfigValuesTest {

    @ParameterizedTest
    @ValueSource(strings = {"db.password", "db.passwd", "db.pwd", "vidocq.mcp.secret", "github.token", "api.key",
            "aws.credentials", "aws.credential", "service.apikey", "service.api-key", "tls.private-key", "PASSWORD",
            "db.Password", "DB.PASSWORD", "db.adminPassword", "vidocq.mcp.requestStateSecret", "oauth.bearerToken",
            "stripe.secretKey", "DB_PASSWORD", "jwt.signing_key", "app.clientSecret"})
    void aKeyWhoseLastSegmentNamesASecretIsSecret(String key) {
        assertTrue(ConfigValues.isSecretKey(key), key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.password1", "db.password2", "app.secret-key-base", "app.secret_key_base",
            "quarkus.oidc.credentials.client-secret.value", "gpg.passphrase", "gpg.passcode", "app.passphrase.value",
            "DB_PASSWORD_1", "mail.smtp.password.value", "%dev.app.secret-key-base"})
    void aKeyThatHoldsASecretWordAsASegmentIsSecret(String key) {
        assertTrue(ConfigValues.isSecretKey(key), key);
        assertEquals("configured", ConfigValues.shown(key, "x", LaunchMode.DEV));
    }

    @Test
    void aQueryParameterThatHoldsASecretWordAsASegmentIsHidden() {
        assertEquals("jdbc:mysql://db/app?user=app&password1=***&ssl=true",
                ConfigValues.withoutCredentials("jdbc:mysql://db/app?user=app&password1=hunter2&ssl=true"));
        assertEquals("log passphrase=*** done", ConfigValues.withoutCredentials("log passphrase=abc done"));
        assertEquals("a.client-secret.value=***", ConfigValues.withoutCredentials("a.client-secret.value=abc"));
    }

    @Test
    void aConfiguredUrlWithABlankInItsSecretsIsHiddenWhole() {
        assertEquals("jdbc:sqlserver://db;user=sa;password=***;encrypt=true",
                ConfigValues.withoutCredentials("jdbc:sqlserver://db;user=sa;password=my secret phrase;encrypt=true"));
        assertEquals("jdbc:mysql://***@db/app", ConfigValues.withoutCredentials("jdbc:mysql://app:a/b?c#d@db/app"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.url", "db.password.file", "vidocq.http.port", "password.policy", "app.name",
            "token.lifetime", "db.passwordHash", "vidocq.secrets.dir", "tokens", "mp.config.profile", ""})
    void aKeyWhoseLastSegmentNamesNoSecretIsShown(String key) {
        assertFalse(ConfigValues.isSecretKey(key), key);
    }

    /** The key the configuration reads: no profile, no quotes, no index; the console checks it, not its spelling. */
    @Test
    void thePlainKeyIsTheOneTheConfigurationReads() {
        assertEquals("vidocq.profile", ConfigValues.plainKey("%dev.vidocq.profile"));
        assertEquals("vidocq.profile", ConfigValues.plainKey("\"vidocq.profile\""));
        assertEquals("vidocq.devconsole.enabled", ConfigValues.plainKey("%test.vidocq.\"devconsole\".enabled"));
        assertEquals("servers.host", ConfigValues.plainKey("servers[0].host"));
        assertEquals("app.api-key", ConfigValues.plainKey("app.api-key[0][1]"));
        assertEquals("greeting.message", ConfigValues.plainKey("greeting.message"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.api-key[0]", "\"db.password\"", "app.\"db.password\"[1]", "%dev.db.password",
            "%dev.\"app.token\""})
    void aSecretKeyWithAProfileQuotesOrAnIndexIsSecret(String key) {
        assertTrue(ConfigValues.isSecretKey(key), key);
    }

    @Test
    void aNullKeyIsNoSecret() {
        assertFalse(ConfigValues.isSecretKey(null));
    }

    @Test
    void theValueOfASecretKeyIsConfigured() {
        assertEquals("configured", ConfigValues.shown("vidocq.mcp.requestStateSecret", "s3cr3t", LaunchMode.DEV));
        assertEquals("configured", ConfigValues.shown("db.adminPassword", "", LaunchMode.DEV),
                "even an empty secret is not shown");
    }

    @Test
    void theTlsPasswordsAreConfigured() {
        // The HTTPS listener's keys (Vidocq/vidocq#872): the passwords never reach the page.
        for (String key : new String[] {"vidocq.tls.key-password", "vidocq.tls.key-store-password",
            "vidocq.tls.trust-store-password", "vidocq.chappe.listener.admin.tls.key-store-password"}) {
            assertEquals("configured", ConfigValues.shown(key, "changeit", LaunchMode.DEV), key);
        }
        assertEquals("/etc/app/server.p12", ConfigValues.shown("vidocq.tls.key-store", "/etc/app/server.p12",
                LaunchMode.DEV), "the path of a store is no secret");
    }

    @Test
    void aValueThatMerelyContainsPasswordIsShownWhenItsKeyIsNoSecret() {
        assertEquals("password", ConfigValues.shown("app.greeting", "password", LaunchMode.DEV));
        assertEquals("reset your password here", ConfigValues.shown("app.hint", "reset your password here",
                LaunchMode.DEV));
        assertEquals("/etc/app/password.txt", ConfigValues.shown("db.password.file", "/etc/app/password.txt",
                LaunchMode.DEV));
    }

    @Test
    void aPlainValueIsShownAsItIs() {
        assertEquals("8081", ConfigValues.shown("vidocq.http.port", "8081", LaunchMode.DEV));
        assertEquals("", ConfigValues.shown("app.empty", "", LaunchMode.DEV));
    }

    @Test
    void aNullValueIsNull() {
        assertNull(ConfigValues.shown("app.name", null, LaunchMode.DEV));
        assertNull(ConfigValues.withoutCredentials(null));
    }

    @ParameterizedTest
    @EnumSource(value = LaunchMode.class, names = "DEV", mode = EnumSource.Mode.EXCLUDE)
    void outsideADevLaunchNoValueIsShown(LaunchMode mode) {
        assertEquals("not shown outside dev", ConfigValues.shown("app.name", "orders", mode));
        assertEquals("not shown outside dev", ConfigValues.shown("db.password", "s3cr3t", mode));
    }

    @Test
    void theUserAndPasswordOfAUrlAreRemoved() {
        assertEquals("postgres://***@db.acme.com:5432/orders",
                ConfigValues.withoutCredentials("postgres://admin:s3cr3t@db.acme.com:5432/orders"));
        assertEquals("jdbc:postgresql://***@localhost/orders",
                ConfigValues.withoutCredentials("jdbc:postgresql://admin:s3cr3t@localhost/orders"));
        assertEquals("https://***@example.com",
                ConfigValues.withoutCredentials("https://token@example.com"));
        assertEquals("mongodb+srv://***@cluster0.example.net/?retryWrites=true",
                ConfigValues.withoutCredentials("mongodb+srv://u:p%40ss@cluster0.example.net/?retryWrites=true"));
    }

    @Test
    void aPasswordThatHoldsAnAtSignIsRemovedWhole() {
        String shown = ConfigValues.withoutCredentials("redis://user:p@ss@cache:6379/0");

        assertEquals("redis://***@cache:6379/0", shown);
    }

    @Test
    void everyUrlOfAListLosesItsCredentials() {
        assertEquals("http://***@a:1,http://***@b:2",
                ConfigValues.withoutCredentials("http://u:one@a:1,http://u:two@b:2"));
    }

    @Test
    void aSecretQueryParameterIsMasked() {
        assertEquals("jdbc:mysql://db/orders?user=app&password=***&ssl=true",
                ConfigValues.withoutCredentials("jdbc:mysql://db/orders?user=app&password=s3cr3t&ssl=true"));
        assertEquals("jdbc:sqlserver://db;databaseName=orders;pwd=***",
                ConfigValues.withoutCredentials("jdbc:sqlserver://db;databaseName=orders;pwd=s3cr3t"));
        assertEquals("https://api.acme.com/v1?PASSWORD=***",
                ConfigValues.withoutCredentials("https://api.acme.com/v1?PASSWORD=s3cr3t"));
        assertEquals("https://api.acme.com/v1?access_token=***",
                ConfigValues.withoutCredentials("https://api.acme.com/v1?access_token=abc#top"),
                "a # may be part of the token");
        assertEquals("https://api.acme.com/v1?apiKey=***&page=2",
                ConfigValues.withoutCredentials("https://api.acme.com/v1?apiKey=abc&page=2"));
    }

    @Test
    void aSecretValueHoldingASeparatorOfTheOtherStyleIsMaskedWhole() {
        assertEquals("jdbc:sqlserver://db;user=sa;password=***;encrypt=true",
                ConfigValues.withoutCredentials("jdbc:sqlserver://db;user=sa;password=Qx7&Wv9;encrypt=true"));
        assertEquals("jdbc:postgresql://db/x?password=***&ssl=true",
                ConfigValues.withoutCredentials("jdbc:postgresql://db/x?password=a;b&c&ssl=true"));
        assertEquals("jdbc:h2:mem:x;PWD=***", ConfigValues.withoutCredentials("jdbc:h2:mem:x;PWD=a;b"));
        assertEquals("https://h/?apiKey=***&page=2", ConfigValues.withoutCredentials("https://h/?apiKey=a?b&page=2"));
    }

    @Test
    void jsonMembersHeadersAndOptionsAreHiddenToo() {
        assertEquals("{\"user\":\"u\",\"password\":\"***\"}",
                ConfigValues.withoutCredentials("{\"user\":\"u\",\"password\":\"hunter2\"}"));
        assertEquals("Authorization: Basic ***", ConfigValues.withoutCredentials("Authorization: Basic dXNlcjpwYXNz"));
        assertEquals("x-api-key: ***", ConfigValues.withoutCredentials("x-api-key: abc123"));
        assertEquals("--db-password *** --port 1", ConfigValues.withoutCredentials("--db-password xyz --port 1"));
        assertEquals("api_key=*** end", ConfigValues.withoutCredentials("api_key=abc end"));
        assertEquals("passage=1 bypass=2 compass=3 keyboard=4",
                ConfigValues.withoutCredentials("passage=1 bypass=2 compass=3 keyboard=4"));
    }

    @Test
    void aHostileValueIsHiddenInLinearTime() {
        for (String shape : new String[] {"&b", "&&", "?password=a&b=c", "%41", "=", ";", "{", "}",
                "a", "a:", "//a", "@", "/", ":", "a://b"}) {
            long small = fastest(() -> ConfigValues.withoutCredentials("?password=a" + shape.repeat(4_000)));
            long large = fastest(() -> ConfigValues.withoutCredentials("?password=a" + shape.repeat(16_000)));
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
    void theUserInfoAfterAnyDoubleSlashIsHiddenUpToItsLastAtSign() {
        assertEquals("9abc://***@h", ConfigValues.withoutCredentials("9abc://u:p@h"));
        assertEquals("a://x b://***@h", ConfigValues.withoutCredentials("a://x b://u:p@h"));
        assertEquals("x://***@q", ConfigValues.withoutCredentials("x://u@v@h/p@q"),
                "a password may hold a slash: an at sign in a path is hidden with it");
        assertEquals("://***@h 1://***@h a:/u@h", ConfigValues.withoutCredentials("://u@h 1://u@h a:/u@h"));
    }

    @Test
    void aPasswordHoldingASlashIsHiddenWhole() {
        assertEquals("jdbc:postgresql://***@db/orders",
                ConfigValues.shown("db.url", "jdbc:postgresql://app:Xy7/Qp4==@db/orders", LaunchMode.DEV));
        assertEquals("mysql://***@db:3306/x?ssl=true",
                ConfigValues.withoutCredentials("mysql://app:a/b/c@db:3306/x?ssl=true"));
    }

    @Test
    void theUserAndPasswordOfAnOracleUrlAreHidden() {
        assertEquals("jdbc:oracle:thin:***@db:1521/ORCL",
                ConfigValues.shown("db.url", "jdbc:oracle:thin:scott/tiger@db:1521/ORCL", LaunchMode.DEV));
        assertEquals("jdbc:oracle:thin:***@//db:1521/svc",
                ConfigValues.withoutCredentials("jdbc:oracle:thin:scott/Xy7+//Qp@4==@//db:1521/svc"));
        assertEquals("jdbc:oracle:thin:@db:1521:orcl",
                ConfigValues.withoutCredentials("jdbc:oracle:thin:@db:1521:orcl"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"otel.exporter.otlp.headers", "otel.exporter.otlp.traces.headers",
            "otel.exporter.otlp.metrics.headers", "otel.exporter.otlp.logs.headers", "OTEL_EXPORTER_OTLP_HEADERS",
            "OTEL_EXPORTER_OTLP_TRACES_HEADERS", "%dev.otel.exporter.otlp.headers"})
    void theOtlpHeadersAreConfigured(String key) {
        assertTrue(ConfigValues.isSecretKey(key), key);
        assertEquals("configured", ConfigValues.shown(key, "Authorization=Bearer abc,x-team=core", LaunchMode.DEV));
    }

    @Test
    void aLogLineSettingTheOtlpHeadersHidesThemToTheEndOfTheLine() {
        assertEquals("exporter otel.exporter.otlp.headers=***\nnext",
                ConfigValues.withoutCredentials("exporter otel.exporter.otlp.headers=Authorization=Bearer abc\nnext"));
        assertEquals("OTEL_EXPORTER_OTLP_HEADERS=***",
                ConfigValues.withoutCredentials("OTEL_EXPORTER_OTLP_HEADERS=api-key=x y"));
    }

    @Test
    void aQueryParameterThatNamesNoSecretIsKept() {
        assertEquals("https://api.acme.com/v1?page=2&passwordPolicy=strict",
                ConfigValues.withoutCredentials("https://api.acme.com/v1?page=2&passwordPolicy=strict"));
    }

    @Test
    void aValueWithoutUrlIsKept() {
        assertEquals("admin@acme.com", ConfigValues.withoutCredentials("admin@acme.com"));
        assertEquals("a=b", ConfigValues.withoutCredentials("a=b"));
    }

    @Test
    void aShownUrlHasNoCredentials() {
        String shown = ConfigValues.shown("db.url", "jdbc:postgresql://admin:s3cr3t@db/x?password=other",
                LaunchMode.DEV);

        assertEquals("jdbc:postgresql://***@db/x?password=***", shown);
        assertFalse(shown.contains("s3cr3t") || shown.contains("other"), shown);
    }
}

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
package io.vidocq.runtime.spi;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the value of a secret {@code key=value} ends in a message or a configured value, and what is masked. */
class SecretValuesTest {

    private static final String SQL_SERVER = "jdbc:sqlserver://db:1433;databaseName=shop";

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        // the separator of the other style is part of the value
        ";user=sa;password=Qx7&Wv9;db=x | ;user=sa;password=***;db=x",
        "?user=u&password=a;b&ssl=true  | ?user=u&password=***&ssl=true",
        "?password=a?b&ssl=true         | ?password=***&ssl=true",
        "?password=a#b&ssl=1            | ?password=***&ssl=1",
        ";password=a,b;x=1              | ;password=***;x=1",
        ";password={a;b};x=1            | ;password=***;x=1",
        // a fragment after a masked value may be the rest of it
        "?password=a&b&ssl=1            | ?password=***&ssl=1",
        "?password=a&&b                 | ?password=***",
        "?password=a&x=1&b&ssl=1        | ?password=***&ssl=1",
        "?password=a&x=1&pwd=b&c        | ?password=***&x=1&pwd=***",
        ";password=a;b                  | ;password=***",
        ";password=a;=b;x=1             | ;password=***;x=1",
        // an empty entry neither ends nor resets anything
        "?password=a&&ssl=1             | ?password=***&&ssl=1",
        // keys: %xx escapes, blanks before =, case, the other secret words
        "?pass%77ord=x&a=1              | ?pass%77ord=***&a=1",
        ";%50WD=x;a=1                   | ;%50WD=***;a=1",
        ";password =x;a=1               | ;password =***;a=1",
        ";PASSWORD=Qx7&Wv9              | ;PASSWORD=***",
        "?passcode=1&passphrase=2&a=b   | ?passcode=***&passphrase=***&a=b",
        "?access_token=1&credential=2   | ?access_token=***&credential=***",
        "?client_secret=1&passwd=2      | ?client_secret=***&passwd=***",
        // mixed styles: the first ? or ; of the token sets where a value ends
        "x://h?a=1;password=b&c=d       | x://h?a=1;password=***&c=d",
        "jdbc:h2:mem:x;user=sa&password=x;a=1 | jdbc:h2:mem:x;user=sa&password=***;a=1",
        // several secrets
        ";password=a;pwd=b;secret=c     | ;password=***;pwd=***;secret=***",
        // no ? or ; before the key: the value runs to the end of the word
        "password=Qx7&Wv9 then          | password=*** then",
        "pwd=hunter2 then               | pwd=*** then",
        "password = hunter2 then        | password =*** then",
        "--password=a;b                 | --password=***",
    })
    void aSecretValueIsMaskedWholeInAMessage(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
    }

    @Test
    void aDriverMessageEchoingTheUrlKeepsEverythingButThePassword() {
        String message = "Login failed: invalid connection string " + SQL_SERVER + ";password=Qx7&Wv9;encrypt=true"
                + " (code 18456)\nretrying with ;PWD=Zz;9 later";
        assertEquals("Login failed: invalid connection string " + SQL_SERVER + ";password=***;encrypt=true"
                + " (code 18456)\nretrying with ;PWD=*** later", SecretValues.maskText(message));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "no secret here: a=b;c=d&e", "jdbc:postgresql://h/db?user=u&ssl=true&bypassCache=1",
        "the password is wrong", "key=value;keyboard=1", "a = b", "=;&?{}", "password", "x=password",
        "\u00e9t\u00e9=1;caf\u00e9", "100% done; 50%x=1",
        // neighbours of the masked forms: short options, other options and headers, JSON values
        "run -p xyz", "run --verbose xyz", "--password", "run --password ", "-password xyz", "Authorization",
        "authorization=x", "Accept: text/html", "key: value", "a: b\nc: d", "\"password\"", "\"user\": \"password\"",
        "passage=1 bypass=2 compass=3 keyboard=4 monkey=5",
        // a URL with no user info, or one already masked
        "jdbc:oracle:thin:@db:1521:orcl", "jdbc:oracle:thin:@//db:1521/svc",
        "jdbc:postgresql://db/shop?user=app@example.com", "x://***@h", "x://***:***@h", "a //b @c",
        "jdbc:oracle:thin:***@db", "mail me at a@b.c", "jdbc:h2:mem:x"})
    void legitimateTextIsLeftUnchanged(String text) {
        assertEquals(text, SecretValues.maskText(text));
        assertEquals(text, SecretValues.maskValue(text));
    }

    @Test
    void nullStaysNull() {
        assertNull(SecretValues.maskText(null));
        assertNull(SecretValues.maskValue(null));
    }

    @Test
    void inAMessageABlankEndsAValueAndTheStyleOfTheWord() {
        assertEquals("password=*** b", SecretValues.maskText("password=a b"));
        assertEquals("a;b password=*** c", SecretValues.maskText("a;b password=x&y c"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "?password=a b&ssl=1                      | ?password=***&ssl=1",
        ";password=my secret phrase;encrypt=true  | ;password=***;encrypt=true",
        ";user=sa;password=a  b c;x=1             | ;user=sa;password=***;x=1",
        "?user=u&password=a b c&ssl=true          | ?user=u&password=***&ssl=true",
        ";PWD=Zz;9 later                          | ;PWD=*** later",
        ";password=a b                            | ;password=*** b",
    })
    void aBlankDoesNotEndAValueWhenASeparatorFollowsOnTheLine(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals("open " + masked + "\nnext b=c", SecretValues.maskText("open " + text + "\nnext b=c"));
    }

    @Test
    void inAValueOnlyASeparatorEndsIt() {
        assertEquals("?password=***&ssl=1", SecretValues.maskValue("?password=a b&ssl=1"));
        assertEquals("password=***", SecretValues.maskValue("password=a b&c=d"));
        assertEquals("a;b password=***;c=1", SecretValues.maskValue("a;b password=x&y z;c=1"));
        assertEquals(";password=***;x=1", SecretValues.maskValue(";password=a; =b;x=1"));
    }

    @Test
    void anUnbalancedBraceMasksTheRest() {
        assertEquals(";password=***", SecretValues.maskText(";password={a;b x;c=1"));
        assertEquals(";password=***", SecretValues.maskText(";password=a}b;c=1"));
        assertEquals(";password=***", SecretValues.maskText(";password=a;{b;c=1"));
    }

    @Test
    void aCallerMayReplaceTheRuleOfTheKeysThatNameASecret() {
        assertEquals("?hotkey=***&a=1", SecretValues.maskValue("?hotkey=x&a=1", k -> k.endsWith("key")));
        assertEquals("?hotkey=*** a=1", SecretValues.maskText("?hotkey=x&y a=1", k -> k.endsWith("key")));
        assertEquals("?pass%77ord=***", SecretValues.maskValue("?pass%77ord=x", "password"::equals),
                "the rule sees the key decoded");
        assertEquals("?hotkey=x&a=1", SecretValues.maskValue("?hotkey=x&a=1"));
    }

    @Test
    void theKeyRule() {
        assertTrue(SecretValues.isSecretKey("pass%77ord"));
        assertTrue(SecretValues.isSecretKey("SSLPassword"));
        assertTrue(SecretValues.isSecretKey("PWD"));
        assertTrue(SecretValues.holdsSecretWord("x.Api_Key"));
        assertFalse(SecretValues.holdsSecretWord("pass%77ord"), "no decoding");
        assertFalse(SecretValues.isSecretKey("bypassCache"));
        assertFalse(SecretValues.isSecretKey("100%"));
        assertFalse(SecretValues.isSecretKey(null));
        assertFalse(SecretValues.holdsSecretWord(null));
        assertTrue(SecretValues.secretWords().contains("password"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "?password='a&b'&ssl=1         | ?password=***&ssl=1",
        "?password=\"a&b\"&ssl=1        | ?password=***&ssl=1",
        "password=\"x y\" next          | password=*** next",
        "password='x y'                 | password=***",
        "password='x y                  | password=***",
        "password='a'b c                | password=*** c",
    })
    void aQuotedValueEndsAtItsMatchingQuote(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals(masked.replace(" c", "").replace(" next", ""),
                SecretValues.maskValue(text.replace(" c", "").replace(" next", "")));
    }

    @Test
    void aJsonSecretMemberIsMasked() {
        assertEquals("{\"user\":\"u\",\"password\":\"***\"}",
                SecretValues.maskText("{\"user\":\"u\",\"password\":\"hunter2\"}"));
        assertEquals("{\"password\": \"***\"}", SecretValues.maskText("{\"password\": \"hun ter2\"}"));
        assertEquals("{\"password\":\"***\",\"x\":1}", SecretValues.maskValue("{\"password\":\"a\\\"b\",\"x\":1}"));
        assertEquals("{\"token\":***,\"a\":1}", SecretValues.maskText("{\"token\":123,\"a\":1}"));
        assertEquals("{\"secret\":***}", SecretValues.maskText("{\"secret\":true}"));
        assertEquals("[{\"pwd\" : ***}]", SecretValues.maskText("[{\"pwd\" : null}]"));
        assertEquals("{\"password\":\"***\"", SecretValues.maskText("{\"password\":\"abc, \\\"x"));
        assertEquals("{\"user\":\"password\",\"a\":\"b\"}",
                SecretValues.maskText("{\"user\":\"password\",\"a\":\"b\"}"), "a value, not a key");
        assertEquals("{\"password\" x", SecretValues.maskText("{\"password\" x"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc.def | Authorization: Bearer ***",
        "authorization:basic dXNlcjpwYXNz              | authorization:basic ***",
        "Proxy-Authorization: Digest a=1, b=2          | Proxy-Authorization: Digest ***",
        "Authorization: Token abc                      | Authorization: Token ***",
        "Authorization: abc def                        | Authorization: ***",
        "Authorization: Bearer                         | Authorization: ***",
        "x-api-key: abc123                             | x-api-key: ***",
        "X-API-KEY : abc123                            | X-API-KEY : ***",
        "apikey: abc123                                | apikey: ***",
    })
    void anAuthorizationOrApiKeyHeaderIsMaskedToTheEndOfItsLine(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals(masked, SecretValues.maskValue(text));
        assertEquals(masked + "\nnext: 1", SecretValues.maskText(text + "\nnext: 1"));
        assertEquals(masked + "\r\nnext", SecretValues.maskValue(text + "\r\nnext"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "run --db-password xyz --port 1 | run --db-password *** --port 1",
        "--api-token  abc               | --api-token  ***",
        "--client-secret\txyz           | --client-secret\t***",
    })
    void aSecretLongOptionHasItsArgumentMasked(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals(masked, SecretValues.maskValue(text));
        assertEquals("run --password=*** --port 1", SecretValues.maskText("run --password=xyz --port 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"apikey", "api_key", "api-key", "access_key", "private_key", "privatekey", "sslkey",
            "client_secret", "X.ApiKey", "AWS_ACCESS_KEY"})
    void keysOfApiAndPrivateKeysAreSecret(String key) {
        assertEquals(key + "=*** end", SecretValues.maskText(key + "=abc end"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "jdbc:oracle:thin:scott/tiger@db:1521/ORCL             | jdbc:oracle:thin:***@db:1521/ORCL",
        "jdbc:oracle:thin:scott/Xy7+//Qp4==@db:1521:orcl       | jdbc:oracle:thin:***@db:1521:orcl",
        "jdbc:oracle:thin:scott/p@ss@//db:1521/svc             | jdbc:oracle:thin:***@//db:1521/svc",
        "jdbc:oracle:thin:scott/ti:g/er@db                     | jdbc:oracle:thin:***@db",
        "JDBC:ORACLE:THIN:scott@db                             | JDBC:ORACLE:THIN:***@db",
        "jdbc:oracle:thin:scott/tiger@db?TNS_ADMIN=/x          | jdbc:oracle:thin:***@db?TNS_ADMIN=/x",
    })
    void theUserAndPasswordOfAnOracleUrlAreMasked(String url, String masked) {
        assertEquals(masked, SecretValues.maskValue(url));
        assertEquals(masked, SecretValues.maskText(url));
        assertEquals("cannot open " + masked + " now", SecretValues.maskText("cannot open " + url + " now"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "jdbc:postgresql://app:pa/ss@db/shop             | jdbc:postgresql://***@db/shop",
        "mysql://app:a/b/c@db:3306/x?ssl=1               | mysql://***@db:3306/x?ssl=1",
        "https://u:p@a@host/p                            | https://***@host/p",
        "jdbc:sqlserver://h;user=admin@srv;password=a&b  | jdbc:sqlserver://***@srv;password=***",
        "//u:p?q@h/x                                     | //***@h/x",
        "x://u:p/q@h/db?mail=a@b.c                       | x://***@h/db?mail=a@b.c",
        "http://u:a,b/c@a:1,jdbc:h2:tcp://u:d/e@b:2      | http://***@a:1,jdbc:h2:tcp://***@b:2",
        "x://u@v@h/p@q                                   | x://***@q",
    })
    void theUserInfoOfAUrlIsMaskedWholeEvenWhenItsPasswordHoldsASlash(String url, String masked) {
        assertEquals(masked, SecretValues.maskValue(url));
        assertEquals(masked, SecretValues.maskText(url));
        assertEquals("at " + masked + "\nnext", SecretValues.maskText("at " + url + "\nnext"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "otel.exporter.otlp.headers=Authorization=Bearer abc,x-team=core | otel.exporter.otlp.headers=***",
        "OTEL_EXPORTER_OTLP_HEADERS=Authorization=Bearer abc              | OTEL_EXPORTER_OTLP_HEADERS=***",
        "otel.exporter.otlp.traces.headers = api-key=x y                  | otel.exporter.otlp.traces.headers = ***",
        "OTEL_EXPORTER_OTLP_LOGS_HEADERS=a=b;c=d                          | OTEL_EXPORTER_OTLP_LOGS_HEADERS=***",
        "%dev.otel.exporter.otlp.metrics.headers=a=b | %dev.otel.exporter.otlp.metrics.headers=***",
    })
    void theOtlpHeadersAreMaskedToTheEndOfTheirLine(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals(masked, SecretValues.maskValue(text));
        assertEquals("set " + masked + "\nnext=1", SecretValues.maskText("set " + text + "\nnext=1"));
        assertEquals(masked, SecretValues.maskText(text, k -> false), "whatever the caller's key rule");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "otel.exporter.otlp.headers: Authorization=Bearer abc | otel.exporter.otlp.headers: ***",
        "OTEL_EXPORTER_OTLP_HEADERS:Authorization=Bearer abc  | OTEL_EXPORTER_OTLP_HEADERS:***",
        "{\"otel.exporter.otlp.headers\":\"Authorization=Bearer abc\",\"n\":1} "
                + "| {\"otel.exporter.otlp.headers\":\"***\",\"n\":1}",
        "{\"OTEL_EXPORTER_OTLP_TRACES_HEADERS\" : \"a=b c\"} | {\"OTEL_EXPORTER_OTLP_TRACES_HEADERS\" : \"***\"}",
    })
    void theOtlpHeadersAreMaskedAfterAColonAndInJson(String text, String masked) {
        assertEquals(masked, SecretValues.maskText(text));
        assertEquals(masked, SecretValues.maskValue(text));
        assertEquals(masked, SecretValues.maskText(text, k -> false), "whatever the caller's key rule");
    }

    @Test
    void theUserInfoStopsAtACharacterNoUrlHolds() {
        String json = "{\"url\":\"http://h/x\",\"owner\":\"a@b.c\",\"n\":1}";
        assertEquals(json, SecretValues.maskText(json));
        assertEquals(json, SecretValues.maskValue(json));
        assertEquals("<http://***@h>, <x@y>", SecretValues.maskText("<http://u:p@h>, <x@y>"));
        assertEquals("{\"url\":\"http://***@h\",\"owner\":\"a@b.c\"}",
                SecretValues.maskText("{\"url\":\"http://u:p/q@h\",\"owner\":\"a@b.c\"}"));
    }

    @Test
    void withNoPathAQueryAtSignIsTakenForTheEndOfTheUserInfo() {
        assertEquals("http://***@b", SecretValues.maskText("http://h?mail=a@b"));
        assertEquals("http://h/?mail=a@b", SecretValues.maskText("http://h/?mail=a@b"));
    }

    @Test
    void theOtlpHeadersKeysNameASecret() {
        assertTrue(SecretValues.isHeadersKey("otel.exporter.otlp.headers"));
        assertTrue(SecretValues.isHeadersKey("otel.exporter.otlp.traces.headers"));
        assertTrue(SecretValues.isHeadersKey("OTEL_EXPORTER_OTLP_HEADERS"));
        assertTrue(SecretValues.isHeadersKey("OTEL_EXPORTER_OTLP_METRICS_HEADERS"));
        assertFalse(SecretValues.isHeadersKey("otel.exporter.otlp.endpoint"));
        assertFalse(SecretValues.isHeadersKey("app.headers"));
        assertFalse(SecretValues.isHeadersKey(null));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "http://u:a/b?c#d@h/db                | http://***@h/db",
        "mysql://app:x/y?z@db:3306/shop       | mysql://***@db:3306/shop",
        "jdbc:mysql://app:pa ss@db/shop       | jdbc:mysql://***@db/shop",
        "jdbc:mysql://app:pa  ss  w@db/shop   | jdbc:mysql://***@db/shop",
        "jdbc:mysql://app:p/q?r s@db:3306/x?a=1 | jdbc:mysql://***@db:3306/x?a=1",
    })
    void theUserInfoOfAUrlIsMaskedWhenItsPasswordHoldsABlankOrASlashThenAQuery(String url, String masked) {
        assertEquals(masked, SecretValues.maskValue(url));
        assertEquals(masked, SecretValues.maskText(url));
        assertEquals("at " + masked + "\nnext a@b", SecretValues.maskText("at " + url + "\nnext a@b"));
    }

    @Test
    void theUserInfoOfAUrlIsMaskedWhenItsPasswordHoldsAQuoteOrAnAngleBracket() {
        assertEquals("x://***@h/db", SecretValues.maskValue("x://u:pa\"ss@h/db"));
        assertEquals("x://***@h/db", SecretValues.maskValue("x://u:pa<ss@h/db"));
        assertEquals("x://***@h/db", SecretValues.maskValue("x://u:pa>ss@h/db"));
        assertEquals("x://***@h/db", SecretValues.maskText("x://u:pa\"ss@h/db"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "jdbc:postgresql://db/shop?user=app@example.com", "http://h:8080/x then a@b", "http://h/x then a@b",
        "http://[::1]:80/x then a@b", "see http://h:8080/x and //y:1 a@b", "x://u:1/b?c=d@e"})
    void aUrlWithNoUserInfoIsStillLeftAlone(String text) {
        assertEquals(text, SecretValues.maskText(text));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "jdbc:oracle:thin:scott/pa?ss@db:1521/ORCL     | jdbc:oracle:thin:***@db:1521/ORCL",
        "jdbc:oracle:thin:scott/pa ss@db:1521/ORCL     | jdbc:oracle:thin:***@db:1521/ORCL",
        "jdbc:oracle:thin:scott/\"p a?s\"@db:1521/ORCL | jdbc:oracle:thin:***@db:1521/ORCL",
        "jdbc:oracle:thin:scott/p?q r@//db/svc?x=1     | jdbc:oracle:thin:***@//db/svc?x=1",
    })
    void theOraclePasswordIsMaskedWhenItHoldsABlankOrAQuestionMark(String url, String masked) {
        assertEquals(masked, SecretValues.maskValue(url));
        assertEquals(masked, SecretValues.maskText(url));
        assertEquals("cannot open " + masked + "\nnow a@b", SecretValues.maskText("cannot open " + url + "\nnow a@b"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "jdbc:h2:file:/tmp/x some a@b", "jdbc:h2:file:/tmp/x?user=a@b.c", "jdbc:postgresql://db/s?mail=a@b",
        "jdbc:oracle:thin:scott/tiger\nnext a@b", "jdbc:h2:mem:x jdbc:oracle:thin:a/b"})
    void aJdbcUrlWithNoOracleUserInfoIsLeftAlone(String text) {
        assertEquals(text, SecretValues.maskText(text));
    }

    /** Inputs whose shape once made the scan go back over the rest of the text for each secret. */
    static Stream<Arguments> hostileShapes() {
        return Stream.of(
                Arguments.of("?password=a", "&b"),
                Arguments.of("?password=a", "&&"),
                Arguments.of("", "?password=a&b=c"),
                Arguments.of("", "password=a&"),
                Arguments.of("?password=a", "&x="),
                Arguments.of("", "%41"),
                Arguments.of("", "="),
                Arguments.of("", ";"),
                Arguments.of(";password=a", ";"),
                Arguments.of(";password=", "{"),
                Arguments.of(";password=", "}"),
                Arguments.of("", ";password={a};"),
                Arguments.of("", "password='a"),
                Arguments.of("", "\"password\":\"a"),
                Arguments.of("", "\"password\" "),
                Arguments.of("", "Authorization: "),
                Arguments.of("", "--password "),
                Arguments.of("", "password "),
                Arguments.of("", "a=b "),
                Arguments.of("", "//"),
                Arguments.of("", "//a/"),
                Arguments.of("", "//a/?"),
                Arguments.of("x", "//a@"),
                Arguments.of("//", ",a:"),
                Arguments.of("//", ",a://"),
                Arguments.of("", "jdbc:"),
                Arguments.of("", "jdbc:a/"),
                Arguments.of("", "jdbc:a//"),
                Arguments.of("", "jdbc:x@"),
                Arguments.of("", "otel.exporter.otlp.headers="),
                Arguments.of("", "otel.exporter.otlp.headers:"),
                Arguments.of("", "\"otel.exporter.otlp.headers\":\""),
                Arguments.of("", "//a\""),
                Arguments.of("", "OTEL_EXPORTER_OTLP_HEADERS "),
                Arguments.of("", "//u:a "),
                Arguments.of("", "//u:a/b?"),
                Arguments.of("", "//u:a?"),
                Arguments.of("", "jdbc:x/y z"),
                Arguments.of("", "jdbc:x/y?z "),
                Arguments.of(";password=a", " b"),
                Arguments.of("", ";password=a b "),
                Arguments.of("", "password=a "));
    }

    @ParameterizedTest
    @MethodSource("hostileShapes")
    void aHostileInputIsScannedInLinearSteps(String head, String repeated) {
        for (boolean message : new boolean[] {true, false}) {
            long small = SecretValues.steps(head + repeated.repeat(10_000), message);
            long large = SecretValues.steps(head + repeated.repeat(40_000), message);
            int length = head.length() + repeated.length() * 40_000;
            assertTrue(large <= 4 * small + 1_000, head + repeated + ": " + small + " then " + large);
            assertTrue(large <= 12L * length, head + repeated + ": " + large + " steps for " + length);
        }
    }

    @Test
    void aHostileInputStillMasksItsSecrets() {
        String text = "?password=a&b=c".repeat(1_000);
        assertFalse(SecretValues.maskText(text).contains("password=a"));
        assertFalse(SecretValues.maskValue(text).contains("password=a"));
    }
}

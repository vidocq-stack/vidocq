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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.data.dev;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failing method shows (spec §7): its class, its message cut at 500, a user:password@ masked. */
class FailuresTest {

    @Test
    void aUserAndPasswordBeforeAnAtAreMasked() {
        assertEquals("cannot reach jdbc:postgresql://***:***@db:5432/shop",
                Failures.mask("cannot reach jdbc:postgresql://app:s3cret@db:5432/shop"));
        assertEquals("no URL here: a:b c", Failures.mask("no URL here: a:b c"));
    }

    @Test
    void theClassThenTheMessageCutAt500() {
        assertEquals("java.lang.IllegalStateException", Failures.text(new IllegalStateException()));
        assertEquals("java.lang.IllegalArgumentException: " + "x".repeat(500) + "…",
                Failures.text(new IllegalArgumentException("x".repeat(600))));
    }

    @Test
    void aCutNeverSplitsASurrogatePair() {
        assertEquals("ab…", Failures.cut("ab\uD83D\uDE00cd", 3));
        assertEquals("abc", Failures.cut("abc", 3));
    }

    @Test
    void passwordParametersAndAPasswordWithAnAtAreMasked() {
        assertEquals("jdbc:h2:mem:x;USER=sa;PASSWORD=***", Failures.mask("jdbc:h2:mem:x;USER=sa;PASSWORD=hunter2"));
        assertEquals("jdbc:postgresql://db/x?user=u&password=***&ssl=true",
                Failures.mask("jdbc:postgresql://db/x?user=u&password=hunter2&ssl=true"));
        assertEquals("pwd=*** then", Failures.mask("pwd=hunter2 then"));
        String masked = Failures.mask("jdbc:mysql://user:p@ss@db:3306/x");
        assertFalse(masked.contains("ss@db") || masked.contains("p@"), masked);
        assertTrue(masked.endsWith("@db:3306/x"), masked);
    }

    @Test
    void anOracleUserAndAPasswordHoldingASlashAreMasked() {
        assertEquals("cannot reach jdbc:oracle:thin:***@db:1521/ORCL now",
                Failures.mask("cannot reach jdbc:oracle:thin:scott/tiger@db:1521/ORCL now"));
        assertEquals("cannot reach jdbc:postgresql://***@db/x",
                Failures.mask("cannot reach jdbc:postgresql://app:Xy7/Qp4==@db/x"));
    }

    @Test
    void aPasswordHoldingASeparatorOfTheOtherStyleIsMaskedWhole() {
        assertEquals("jdbc:sqlserver://db;user=sa;password=***;encrypt=true",
                Failures.mask("jdbc:sqlserver://db;user=sa;password=Qx7&Wv9;encrypt=true"));
        assertEquals("jdbc:postgresql://db/x?password=***&ssl=true",
                Failures.mask("jdbc:postgresql://db/x?password=a;b&c&ssl=true"));
        assertEquals("jdbc:h2:mem:x;PASSWORD=*** then", Failures.mask("jdbc:h2:mem:x;PASSWORD=a;b then"));
    }

    @Test
    void jsonMembersHeadersOptionsAndApiKeysAreMaskedToo() {
        assertEquals("{\"user\":\"u\",\"password\":\"***\"}",
                Failures.mask("{\"user\":\"u\",\"password\":\"hunter2\"}"));
        assertEquals("Authorization: Bearer ***", Failures.mask("Authorization: Bearer abc.def"));
        assertEquals("--db-password *** --port 1", Failures.mask("--db-password xyz --port 1"));
        assertEquals("a@***:***@d ***:***@z ::y@z", Failures.mask("a@b:c@d x::y@z ::y@z"),
                "the user is the first run before a colon");
        assertEquals("api_key=*** sslkey=*** client_secret=*** end",
                Failures.mask("api_key=a sslkey=b client_secret=c end"));
        assertEquals("passage=1 bypass=2 compass=3 keyboard=4",
                Failures.mask("passage=1 bypass=2 compass=3 keyboard=4"));
    }

    @Test
    void aHostileMessageIsMaskedInLinearTime() {
        for (String shape : new String[] {"&b", "&&", "?password=a&b=c", "%41", "=", ";", "{", "}", "x:", "x@", "a",
                "a:", "//a", "@", "/", ":", "a://b"}) {
            long small = fastest(() -> Failures.mask("?password=a" + shape.repeat(4_000)));
            long large = fastest(() -> Failures.mask("?password=a" + shape.repeat(16_000)));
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
    void theSummaryIsOneLineAndTheBodyKeepsTheLines() {
        IllegalStateException failure = new IllegalStateException("NULL non permis\nNULL not allowed\r\nSQL: INSERT");
        assertEquals("java.lang.IllegalStateException: NULL non permis NULL not allowed SQL: INSERT",
                Failures.line(Failures.text(failure)));
        assertTrue(Failures.text(failure).contains("\nNULL not allowed"));
    }
}

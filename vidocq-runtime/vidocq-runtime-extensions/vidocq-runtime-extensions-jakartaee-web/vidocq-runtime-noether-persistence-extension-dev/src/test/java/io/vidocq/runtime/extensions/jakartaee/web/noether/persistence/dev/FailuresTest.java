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
package io.vidocq.runtime.extensions.jakartaee.web.noether.persistence.dev;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the page shows of a failure: its password and the user of a URL masked. */
class FailuresTest {

    private static final String NAME = "IllegalStateException: ";

    /** Shapes whose masking once went back over the rest of the text for each secret. */
    private static final String[] HOSTILE = {"&b", "&&", "?password=a&b=c", "%41", "=", ";", "{", "}",
                "a", "a:", "//a", "@", "/", ":", "a://b"};

    @Test
    void jsonMembersHeadersOptionsAndApiKeysAreMaskedToo() {
        assertEquals(NAME + "{\"user\":\"u\",\"password\":\"***\"}",
                Failures.text(new IllegalStateException("{\"user\":\"u\",\"password\":\"hunter2\"}")));
        assertEquals(NAME + "Authorization: Bearer ***",
                Failures.text(new IllegalStateException("Authorization: Bearer abc.def")));
        assertEquals(NAME + "--db-password *** --port 1",
                Failures.text(new IllegalStateException("--db-password xyz --port 1")));
        assertEquals(NAME + "apikey=*** privatekey=*** end",
                Failures.text(new IllegalStateException("apikey=a privatekey=b end")));
        assertEquals(NAME + "passage=1 bypass=2 compass=3 keyboard=4",
                Failures.text(new IllegalStateException("passage=1 bypass=2 compass=3 keyboard=4")));
    }

    @Test
    void aHostileMessageIsMaskedInLinearTime() {
        for (String shape : HOSTILE) {
            long small = fastest(() -> Failures.text(new IllegalStateException("?password=a" + shape.repeat(4_000))));
            long large = fastest(() -> Failures.text(new IllegalStateException("?password=a" + shape.repeat(16_000))));
            assertTrue(large < 10 * small + 50_000_000L, shape + ": " + small + " ns, then " + large + " ns");
        }
    }

    @Test
    void aHostileUserInfoIsMaskedInLinearTime() {
        for (String shape : HOSTILE) {
            long small = fastest(() -> Failures.text(new IllegalStateException("//" + shape.repeat(4_000))));
            long large = fastest(() -> Failures.text(new IllegalStateException("//" + shape.repeat(16_000))));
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
    void aPasswordHoldingASeparatorOfTheOtherStyleIsMaskedWhole() {
        assertEquals("IllegalStateException: jdbc:sqlserver://db;user=sa;password=***;encrypt=true",
                Failures.text(new IllegalStateException("jdbc:sqlserver://db;user=sa;password=Qx7&Wv9;encrypt=true")));
        assertEquals("IllegalStateException: jdbc:postgresql://db/x?pwd=***&ssl=true then",
                Failures.text(new IllegalStateException("jdbc:postgresql://db/x?pwd=a;b&c&ssl=true then")));
    }

    @Test
    void theUserOfAUrlIsMaskedAndPlainTextKept() {
        assertEquals("IllegalStateException: cannot reach jdbc:postgresql://***@db/x",
                Failures.text(new IllegalStateException("cannot reach jdbc:postgresql://app:s3cret@db/x")));
        assertEquals("IllegalStateException: no table a=b;c", Failures.text(new IllegalStateException(
                "no table a=b;c")));
        assertEquals("IllegalStateException", Failures.text(new IllegalStateException()));
    }

    @Test
    void anOracleUserAndAPasswordHoldingASlashAreMasked() {
        assertEquals(NAME + "cannot reach jdbc:oracle:thin:***@db:1521/ORCL now", Failures.text(
                new IllegalStateException("cannot reach jdbc:oracle:thin:scott/tiger@db:1521/ORCL now")));
        assertEquals(NAME + "cannot reach jdbc:postgresql://***@db/x", Failures.text(
                new IllegalStateException("cannot reach jdbc:postgresql://app:Xy7/Qp4==@db/x")));
    }
}

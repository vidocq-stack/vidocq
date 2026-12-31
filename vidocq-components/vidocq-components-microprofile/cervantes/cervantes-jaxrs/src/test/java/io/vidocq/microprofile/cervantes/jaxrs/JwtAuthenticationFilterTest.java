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
package io.vidocq.microprofile.cervantes.jaxrs;

import io.vidocq.microprofile.cervantes.api.JwtValidationException;
import io.vidocq.microprofile.cervantes.api.JwtValidator;
import io.vidocq.microprofile.cervantes.jaxrs.CassiniTestDoubles.FakeRequestContext;
import io.vidocq.microprofile.cervantes.cdi.JsonWebTokenContext;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Authentication filter: Bearer extraction, validation, SecurityContext / abort 401. */
class JwtAuthenticationFilterTest {

    private final JsonWebToken validToken = CassiniTestDoubles.token("alice", Set.of("admin"));

    private final JwtValidator validator = raw -> {
        if ("good".equals(raw)) return validToken;
        throw new JwtValidationException("invalid: " + raw);
    };

    @Test
    void validBearer_setsSecurityContextAndCdiToken() {
        JsonWebTokenContext context = new JsonWebTokenContext();
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(validator, context);

        FakeRequestContext rc = new FakeRequestContext().authorization("Bearer good");
        filter.filter(rc);

        assertFalse(rc.isAborted());
        assertInstanceOf(JwtSecurityContext.class, rc.getSecurityContext());
        assertSame(validToken, rc.getSecurityContext().getUserPrincipal());
        assertSame(validToken, context.current().orElseThrow());
    }

    @Test
    void invalidBearer_abortsWith401() {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(validator, new JsonWebTokenContext());

        FakeRequestContext rc = new FakeRequestContext().authorization("Bearer rubbish");
        filter.filter(rc);

        assertTrue(rc.isAborted());
        assertEquals(401, rc.abortedStatus());
        assertEquals("Bearer realm=\"MP-JWT\", error=\"invalid_token\"", rc.challenge());
    }

    /** One line per refusal, for whoever turns DEBUG on: why, and nothing of the token (BUG-20261205-56). */
    @Test
    void refusedToken_isLoggedAtDebugWithItsReasonAndWithoutTheToken() {
        JwtValidator refusing = raw -> {
            throw new JwtValidationException("no verification key found (kid=k1\r\nforged line) in " + raw);
        };
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(refusing, new JsonWebTokenContext());

        List<LogRecord> log = logOf(filter, "Bearer aaa.bbb.ccc");

        assertEquals(1, log.size());
        assertEquals(Level.FINE, log.getFirst().getLevel());
        assertEquals("Bearer token refused: no verification key found (kid=k1  forged line) in <token>",
                log.getFirst().getMessage());
        assertNull(log.getFirst().getThrown(), "a cause may quote the token");
    }

    /** A token's header is the client's: it does not decide how long a line of the log is. */
    @Test
    void refusedToken_isLoggedWithAReasonOfBoundedLength() {
        JwtValidator refusing = raw -> {
            throw new JwtValidationException("unsupported 'alg' header: " + "x".repeat(10_000));
        };
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(refusing, new JsonWebTokenContext());

        List<LogRecord> log = logOf(filter, "Bearer aaa.bbb.ccc");

        assertTrue(log.getFirst().getMessage().length() < 300, log.getFirst().getMessage());
    }

    /** MP-JWT off: the caller stays anonymous whatever token he sends, and the log says so once. */
    @Test
    void tokenWithoutAVerificationKey_isIgnoredWithOneWarning() {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(null, new JsonWebTokenContext());

        List<LogRecord> log = logOf(filter, null, "Bearer aaa.bbb.ccc", "Bearer aaa.bbb.ccc");

        assertEquals(1, log.size());
        assertEquals(Level.WARNING, log.getFirst().getLevel());
        assertTrue(log.getFirst().getMessage().contains("mp.jwt.verify.publickey"), log.getFirst().getMessage());
        assertFalse(log.getFirst().getMessage().contains("aaa"), log.getFirst().getMessage());
    }

    /** What the filter logs for a request per {@code Authorization} header. */
    private static List<LogRecord> logOf(JwtAuthenticationFilter filter, String... authorizations) {
        List<LogRecord> records = new ArrayList<>();
        Logger logger = Logger.getLogger(JwtAuthenticationFilter.class.getName());
        Level level = logger.getLevel();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord logRecord) { records.add(logRecord); }
            @Override public void flush() { /* kept in memory */ }
            @Override public void close() { /* nothing to release */ }
        };
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            for (String authorization : authorizations) {
                filter.filter(new FakeRequestContext().authorization(authorization));
            }
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(level);
        }
        return records;
    }

    @Test
    void missingAuthorization_leavesRequestAnonymous() {
        JsonWebTokenContext context = new JsonWebTokenContext();
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(validator, context);

        FakeRequestContext rc = new FakeRequestContext(); // no Authorization header
        filter.filter(rc);

        assertFalse(rc.isAborted(), "anonymous request must not be aborted by authentication");
        assertNull(rc.getSecurityContext());
        assertTrue(context.current().isEmpty());
    }

    @Test
    void nonBearerScheme_isIgnored() {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(validator, new JsonWebTokenContext());

        FakeRequestContext rc = new FakeRequestContext().authorization("Basic dXNlcjpwYXNz");
        filter.filter(rc);

        assertFalse(rc.isAborted());
        assertNull(rc.getSecurityContext());
    }
}

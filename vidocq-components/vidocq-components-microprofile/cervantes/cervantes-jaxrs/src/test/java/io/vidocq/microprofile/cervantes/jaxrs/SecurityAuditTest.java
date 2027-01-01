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
import io.vidocq.microprofile.cervantes.cdi.JsonWebTokenContext;
import io.vidocq.microprofile.cervantes.jaxrs.CassiniTestDoubles.FakeRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The events the authentication filter writes on the security audit log {@value SecurityAudit#LOGGER_NAME}. */
class SecurityAuditTest {

    private static final String TOKEN = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJhbGljZSJ9.c2ln";

    @Test
    void anAcceptedTokenIsLoggedAtInfoWithItsCaller() {
        JwtValidator accepting = raw -> CassiniTestDoubles.token("alice", Set.of("admin"));

        List<LogRecord> log = audit(accepting, "Bearer " + TOKEN);

        assertEquals(1, log.size());
        assertEquals(Level.INFO, log.getFirst().getLevel());
        assertEquals("event=token outcome=success mechanism=MP-JWT user=alice remote=- uri=/api/orders reason=-",
                log.getFirst().getMessage());
    }

    @Test
    void aRefusedTokenIsLoggedAtWarningWithAReasonCodeAndNothingOfTheToken() {
        JwtValidator refusing = raw -> {
            throw new JwtValidationException("token has expired");
        };

        List<LogRecord> log = audit(refusing, "Bearer " + TOKEN);

        assertEquals(1, log.size());
        assertEquals(Level.WARNING, log.getFirst().getLevel());
        assertEquals("event=token outcome=failure mechanism=MP-JWT user=- remote=- uri=/api/orders reason=expired",
                log.getFirst().getMessage());
        assertFalse(log.getFirst().getMessage().contains("eyJ"));
    }

    @Test
    void aRequestWithoutATokenWritesNothing() {
        assertEquals(List.of(), audit(raw -> CassiniTestDoubles.token("alice", Set.of()), (String) null));
    }

    /** The messages of the validators of cervantes-core, each with its code. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "token has expired|expired",
            "token is older than mp.jwt.verify.token.age=60s|expired",
            "token 'iat' claim is older than 'exp' claim (iat > exp)|claims",
            "token is not yet valid ('nbf' in the future)|not-yet-valid",
            "token 'iat' claim is in the future|not-yet-valid",
            "issuer mismatch (expected 'https://issuer.example')|issuer",
            "audience mismatch (none of [orders])|audience",
            "invalid signature|signature",
            "signature verification error for RS256|signature",
            "unsupported or missing 'alg' header: none|algorithm",
            "unsigned token (empty signature) is not accepted|algorithm",
            "token algorithm RS256 does not match the configured mp.jwt.verify.publickey.algorithm=ES256|algorithm",
            "token algorithm RS384 is accepted only when mp.jwt.verify.publickey.algorithm=RS384 is configured"
                    + " (unset, only RS256 and ES256 are accepted)|algorithm",
            "unsupported 'crit' header|malformed",
            "no verification key found (kid=expired)|key",
            "JWKS unavailable: the last fetch failed, next attempt in at most 30s|key",
            "received an encrypted JWT (JWE) but no decryption key is configured|encryption",
            "JWE content decryption/authentication failed|encryption",
            "missing required 'exp' claim|claims",
            "token must have at least one of 'upn', 'preferred_username', or 'sub' claims|claims",
            "a JWT must have exactly 3 dot-separated parts, got 2|malformed",
            "invalid base64url in JWT header|malformed",
            "invalid JSON in JWT payload|malformed",
            "empty token|malformed",
            "something nobody foresaw|invalid",
    })
    void aValidatorMessageGetsItsCode(String message, String code) {
        assertEquals(code, SecurityAudit.reasonCode(message));
    }

    @Test
    void aValueTheClientWroteIsEscaped() {
        assertEquals("\"eve\\u000d\\u000aevent=token\"", SecurityAudit.value("eve\r\nevent=token"));
        assertEquals("alice", SecurityAudit.value("alice"));
        assertEquals("-", SecurityAudit.value(null));
    }

    /** A request target that is no URI makes the runtime fail to build the request URI: the line says {@code -}. */
    @Test
    void aRequestTargetThatIsNoUriDoesNotDecideTheOutcome() {
        JwtValidator refusing = raw -> {
            throw new JwtValidationException("invalid signature");
        };
        FakeRequestContext refused = new FakeRequestContext().authorization("Bearer " + TOKEN)
                .uriFails(new IllegalArgumentException("Illegal character in path at index 5: /a|b"));
        FakeRequestContext accepted = new FakeRequestContext().authorization("Bearer " + TOKEN)
                .uriFails(new IllegalArgumentException("Illegal character in path at index 5: /a|b"));

        List<LogRecord> log = new ArrayList<>();
        Logger logger = Logger.getLogger(SecurityAudit.LOGGER_NAME);
        Handler handler = new Handler() {
            @Override public void publish(LogRecord logRecord) { log.add(logRecord); }
            @Override public void flush() { /* kept in memory */ }
            @Override public void close() { /* nothing to release */ }
        };
        boolean parents = logger.getUseParentHandlers();
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        try {
            new JwtAuthenticationFilter(refusing, new JsonWebTokenContext()).filter(refused);
            new JwtAuthenticationFilter(raw -> CassiniTestDoubles.token("alice", Set.of()), new JsonWebTokenContext())
                    .filter(accepted);
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(parents);
        }

        assertEquals(401, refused.abortedStatus());
        assertFalse(accepted.isAborted());
        assertEquals(2, log.size());
        assertEquals("event=token outcome=failure mechanism=MP-JWT user=- remote=- uri=- reason=signature",
                log.get(0).getMessage());
        assertEquals("event=token outcome=success mechanism=MP-JWT user=alice remote=- uri=- reason=-",
                log.get(1).getMessage());
    }

    /** What the filter writes on the audit log for a request to {@code /api/orders} per {@code Authorization}. */
    private static List<LogRecord> audit(JwtValidator validator, String... authorizations) {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(validator, new JsonWebTokenContext());
        List<LogRecord> records = new ArrayList<>();
        Logger logger = Logger.getLogger(SecurityAudit.LOGGER_NAME);
        Handler handler = new Handler() {
            @Override public void publish(LogRecord logRecord) { records.add(logRecord); }
            @Override public void flush() { /* kept in memory */ }
            @Override public void close() { /* nothing to release */ }
        };
        boolean parents = logger.getUseParentHandlers();
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        try {
            for (String authorization : authorizations) {
                filter.filter(new FakeRequestContext().authorization(authorization).uri("http://localhost/api/orders"));
            }
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(parents);
        }
        return records;
    }
}

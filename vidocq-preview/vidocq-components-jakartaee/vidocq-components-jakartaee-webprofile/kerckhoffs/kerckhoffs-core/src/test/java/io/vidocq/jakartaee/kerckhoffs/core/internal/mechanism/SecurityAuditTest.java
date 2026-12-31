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
package io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism;

import io.vidocq.jakartaee.kerckhoffs.core.internal.identitystore.DefaultIdentityStoreHandler;
import io.vidocq.jakartaee.kerckhoffs.core.internal.identitystore.InMemoryIdentityStore;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;
import jakarta.security.enterprise.identitystore.InMemoryIdentityStoreDefinition;
import jakarta.security.enterprise.identitystore.InMemoryIdentityStoreDefinition.Credentials;
import org.junit.jupiter.api.Test;

import javax.security.auth.Subject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The logins the built-in mechanisms write on the security audit log {@value SecurityAudit#LOGGER_NAME}. */
class SecurityAuditTest {

    @InMemoryIdentityStoreDefinition({@Credentials(callerName = "reza", password = "secret1", groups = "foo")})
    private static final class Store { }

    private static final Supplier<IdentityStoreHandler> HANDLER = () -> new DefaultIdentityStoreHandler(
            List.of(InMemoryIdentityStore.of(Store.class.getAnnotation(InMemoryIdentityStoreDefinition.class))));

    private final Fakes.Exchange exchange = new Fakes.Exchange();
    private final Map<String, Object> policy = new HashMap<>(Map.of(DefaultHttpMessageContext.MANDATORY, "true"));

    private DefaultHttpMessageContext context(Map<String, String> headers) {
        var info = new Fakes.Info(Fakes.request(new HashMap<>(), new ArrayList<>(), headers, exchange),
                Fakes.response(new ArrayList<>()), policy);
        return new DefaultHttpMessageContext(info, new Subject(), callbacks -> { });
    }

    private void basic(String userColonPassword) {
        var mechanism = new BasicAuthenticationMechanism("realm", HANDLER);
        var context = context(Map.of("Authorization", "Basic "
                + Base64.getEncoder().encodeToString(userColonPassword.getBytes(StandardCharsets.UTF_8))));
        mechanism.validateRequest(context.getRequest(), context.getResponse(), context);
    }

    private void form(String user, String password) {
        exchange.method = "POST";
        exchange.uri = "/app/j_security_check";
        exchange.parameters.clear();
        if (user != null) exchange.parameters.put("j_username", user);
        if (password != null) exchange.parameters.put("j_password", password);
        var mechanism = new FormAuthenticationMechanism("/login", "/login-error", true, HANDLER);
        var context = context(Map.of());
        mechanism.validateRequest(context.getRequest(), context.getResponse(), context);
    }

    @Test
    void aBasicLoginAndAFailedOneAreLoggedWithoutThePassword() {
        exchange.uri = "/app/servlet";
        List<String[]> log = Capture.of(() -> {
            basic("reza:wrong-guess");
            basic("reza:secret1");
        });

        assertEquals(2, log.size());
        assertEquals("WARNING", log.get(0)[0]);
        assertEquals("event=login outcome=failure mechanism=BASIC user=reza remote=192.0.2.1 uri=/app/servlet"
                + " reason=invalid-credentials", log.get(0)[1]);
        assertEquals("INFO", log.get(1)[0]);
        assertEquals("event=login outcome=success mechanism=BASIC user=reza remote=192.0.2.1 uri=/app/servlet"
                + " reason=-", log.get(1)[1]);
        assertFalse(log.get(0)[1].contains("wrong-guess"));
    }

    @Test
    void aFormLoginAFailedOneAndOneWithoutAPasswordAreLogged() {
        List<String[]> log = Capture.of(() -> {
            form("reza", "wrong-guess");
            form("reza", null);
            form("reza", "secret1");
        });

        assertEquals(List.of(
                "WARNING event=login outcome=failure mechanism=FORM user=reza remote=192.0.2.1"
                        + " uri=/app/j_security_check reason=invalid-credentials",
                "WARNING event=login outcome=failure mechanism=FORM user=reza remote=192.0.2.1"
                        + " uri=/app/j_security_check reason=missing-credentials",
                "INFO event=login outcome=success mechanism=FORM user=reza remote=192.0.2.1"
                        + " uri=/app/j_security_check reason=-"),
                log.stream().map(r -> r[0] + " " + r[1]).toList());
    }

    @Test
    void aUserNameThatForgesALineIsEscaped() {
        assertEquals("\"eve\\u000d\\u000aevent=login\"", SecurityAudit.escaped("eve\r\nevent=login"));
        assertEquals("\"say \\\"hi\\\"\"", SecurityAudit.escaped("say \"hi\""));
        assertEquals("reza", SecurityAudit.escaped("reza"));
        assertEquals("-", SecurityAudit.escaped(null));
        assertEquals(259, SecurityAudit.escaped("a".repeat(1000)).length());
    }

    /**
     * Captures the records of the audit logger while {@code action} runs, as {level, message} pairs. kerckhoffs-core
     * does not read java.logging; the tests are patched into its module, so the read edge comes first.
     */
    private static final class Capture {
        static List<String[]> of(Runnable action) {
            SecurityAuditTest.class.getModule()
                    .addReads(ModuleLayer.boot().findModule("java.logging").orElseThrow());
            return Jul.run(action);
        }
    }

    /** Holds every java.util.logging reference, so it is linked only after the read edge exists. */
    private static final class Jul {
        static List<String[]> run(Runnable action) {
            List<String[]> records = new ArrayList<>();
            var logger = java.util.logging.Logger.getLogger(SecurityAudit.LOGGER_NAME);
            var handler = new java.util.logging.Handler() {
                @Override public void publish(java.util.logging.LogRecord r) {
                    records.add(new String[] {r.getLevel().getName(), r.getMessage()});
                }
                @Override public void flush() { /* kept in memory */ }
                @Override public void close() { /* nothing to release */ }
            };
            boolean parents = logger.getUseParentHandlers();
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            try {
                action.run();
            } finally {
                logger.removeHandler(handler);
                logger.setUseParentHandlers(parents);
            }
            return records;
        }
    }
}

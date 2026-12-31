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
package io.vidocq.runtime.extensions.jakartaee.foy;

import io.vidocq.jakartaee.foy.chappe.FoyChappeBoot;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import io.vidocq.runtime.spi.config.VidocqConfig;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntSupplier;

/**
 * The user base and the transport rules of Servlet security (Servlet 6.1 chapter 13), handed to Foy.
 * The user base is the application's {@link IdentityStore} bean when it has one, else the users of
 * {@code vidocq.servlet.users.<name>.password}, {@code .subject-dn} and {@code .roles}. A password user is meant
 * for development: Foy keeps only a salted digest of each password, but the configuration holds it in clear. A
 * subject user is a certificate user of CLIENT-CERT: a TLS client whose leaf certificate has that subject DN.
 *
 * @param users                  the configured users, by name
 * @param confidentialPort       {@code vidocq.servlet.confidential-port}: the HTTPS port a
 *                               CONFIDENTIAL constraint redirects to; empty: the port the runtime's HTTPS
 *                               listener is bound to, and such a request gets 403 when there is none
 * @param rotateSessionIdOnLogin {@code vidocq.servlet.rotate-session-id-on-login}; empty: Foy's
 *                               default, on
 * @param formLoginOriginCheck   {@code vidocq.servlet.form-login-origin-check}: whether {@code j_security_check}
 *                               refuses a login posted from another site; empty: Foy's default, on
 */
record ServletSecurity(List<User> users, OptionalInt confidentialPort, Optional<Boolean> rotateSessionIdOnLogin,
                       Optional<Boolean> formLoginOriginCheck) {

    static final String USERS_PREFIX = "vidocq.servlet.users.";
    static final String CONFIDENTIAL_PORT = "vidocq.servlet.confidential-port";
    static final String ROTATE_SESSION_ID = "vidocq.servlet.rotate-session-id-on-login";
    static final String FORM_LOGIN_ORIGIN_CHECK = "vidocq.servlet.form-login-origin-check";
    private static final String SUBJECT_DN = ".subject-dn";
    /** The keys of a user, after {@code vidocq.servlet.users.<name>.}. */
    private static final Set<String> PROPERTIES = Set.of("password", "subject-dn", "roles");

    /**
     * A configured user; {@code password} is wiped once handed to Foy.
     *
     * @param password  the password, {@code null} for a user that only logs in by certificate
     * @param subjectDn the subject DN of its client certificate, {@code null} for a user that only logs in by password
     */
    // A char[], not a String, so that it can be wiped; equals, hashCode and toString are written for it below.
    @SuppressWarnings("ArrayRecordComponent")
    record User(String name, char[] password, List<String> roles, String subjectDn) {

        /** A user that logs in by password only. */
        User(String name, char[] password, List<String> roles) {
            this(name, password, roles, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof User(String otherName, char[] otherSecret, List<String> otherRoles,
                                         String otherSubject)
                    && name.equals(otherName) && Arrays.equals(password, otherSecret) && roles.equals(otherRoles)
                    && Objects.equals(subjectDn, otherSubject);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * (31 * name.hashCode() + Arrays.hashCode(password)) + roles.hashCode())
                    + Objects.hashCode(subjectDn);
        }

        /** Leaves the secret out. */
        @Override
        public String toString() {
            return "User[name=" + name + ", roles=" + roles + (subjectDn == null ? "" : ", subjectDn=" + subjectDn)
                    + "]";
        }
    }

    static ServletSecurity from(VidocqConfig config) {
        Set<String> names = new TreeSet<>();
        for (String key : config.getPropertyNames()) {
            if (!key.startsWith(USERS_PREFIX)) continue;
            String rest = key.substring(USERS_PREFIX.length());
            int dot = rest.lastIndexOf('.');
            String property = dot < 0 ? "" : rest.substring(dot + 1);
            if (dot <= 0 || !PROPERTIES.contains(property)) {
                throw new IllegalArgumentException("unknown key " + key + ": a user is configured with "
                        + USERS_PREFIX + "<name>.password or " + USERS_PREFIX + "<name>.subject-dn, and "
                        + USERS_PREFIX + "<name>.roles");
            }
            names.add(rest.substring(0, dot));
        }
        List<User> users = new ArrayList<>();
        for (String name : names) {
            String passwordKey = USERS_PREFIX + name + ".password";
            String subjectKey = USERS_PREFIX + name + SUBJECT_DN;
            Optional<String> password = config.getValue(passwordKey);
            Optional<String> subject = config.getValue(subjectKey).map(String::trim).filter(v -> !v.isEmpty());
            if (password.isEmpty() && subject.isEmpty()) {
                throw new IllegalArgumentException("user '" + name + "' has neither a password nor a certificate"
                        + " subject: set " + passwordKey + ", or " + subjectKey + " for CLIENT-CERT");
            }
            List<String> roles = config.getValue(USERS_PREFIX + name + ".roles")
                    .map(r -> Arrays.stream(r.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList())
                    .orElse(List.of());
            users.add(new User(name, password.map(String::toCharArray).orElse(null), roles, subject.orElse(null)));
        }
        OptionalInt port = config.getValue(CONFIDENTIAL_PORT).map(v -> OptionalInt.of(port(v)))
                .orElse(OptionalInt.empty());
        Optional<Boolean> rotate = config.getValue(ROTATE_SESSION_ID).map(v -> flag(ROTATE_SESSION_ID, v));
        Optional<Boolean> originCheck = config.getValue(FORM_LOGIN_ORIGIN_CHECK)
                .map(v -> flag(FORM_LOGIN_ORIGIN_CHECK, v));
        return new ServletSecurity(List.copyOf(users), port, rotate, originCheck);
    }

    /**
     * Configures {@code builder}.
     *
     * @param bean      the application's {@link IdentityStore} bean, if any
     * @param httpsPort the port the runtime's HTTPS listener is bound to, asked at each plain request under a
     *                  CONFIDENTIAL constraint when {@value #CONFIDENTIAL_PORT} is not set; {@code -1}: none
     * @throws IllegalStateException when there is both a bean and configured users
     */
    void applyTo(FoyChappeBoot.Builder builder, Optional<IdentityStore> bean, IntSupplier httpsPort) {
        if (bean.isPresent() && !users.isEmpty()) {
            throw new IllegalStateException("the application has an IdentityStore bean and configures "
                    + USERS_PREFIX + "*: keep one user base");
        }
        bean.ifPresent(builder::identityStore);
        for (User user : users) {
            String[] roles = user.roles().toArray(String[]::new);
            if (user.password() != null) {
                builder.user(user.name(), user.password(), roles);
                Arrays.fill(user.password(), '\0');
            }
            if (user.subjectDn() != null) {
                try {
                    builder.certificateUser(user.subjectDn(), roles);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(USERS_PREFIX + user.name() + SUBJECT_DN + ": "
                            + e.getMessage(), e);
                }
            }
        }
        if (confidentialPort.isPresent()) {
            try {
                builder.confidentialPort(confidentialPort.getAsInt());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(CONFIDENTIAL_PORT + ": " + e.getMessage(), e);
            }
        } else {
            // Known once the listener is bound, after this deployment: vidocq.https.port=0 picks it then.
            builder.confidentialPort(httpsPort);
        }
        rotateSessionIdOnLogin.ifPresent(builder::rotateSessionIdOnLogin);
        formLoginOriginCheck.ifPresent(builder::formLoginOriginCheck);
    }

    /** The application's {@link IdentityStore} bean; empty without a bean manager or a bean. */
    static Optional<IdentityStore> identityStoreBean(BeanManager beanManager) {
        if (beanManager == null) return Optional.empty();
        Set<Bean<?>> beans = beanManager.getBeans(IdentityStore.class);
        if (beans.isEmpty()) return Optional.empty();
        Bean<?> bean = beanManager.resolve(beans);
        return Optional.of((IdentityStore) beanManager.getReference(bean, IdentityStore.class,
                beanManager.createCreationalContext(bean)));
    }

    private static int port(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(CONFIDENTIAL_PORT + " must be a port number, got '" + value + "'", e);
        }
    }

    private static boolean flag(String key, String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false, got '" + value + "'");
        };
    }
}

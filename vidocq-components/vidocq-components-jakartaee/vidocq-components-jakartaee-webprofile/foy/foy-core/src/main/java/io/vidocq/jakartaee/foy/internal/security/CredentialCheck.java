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
package io.vidocq.jakartaee.foy.internal.security;

import io.vidocq.jakartaee.foy.spi.security.Identity;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import jakarta.servlet.http.HttpServletRequest;

import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Calls an {@link IdentityStore} the way every Foy mechanism must: fail closed, wipe, log no credential. The
 * overloads that take the request write the login, or its failure and why, on the security audit log.
 */
public final class CredentialCheck {

    private static final System.Logger LOG = System.getLogger(CredentialCheck.class.getName());

    private CredentialCheck() {}

    /**
     * Validates {@code username}/{@code password} and wipes {@code password}, whatever the outcome.
     * A store that throws or returns {@code null} refuses. The refusal is logged at WARNING with the
     * store class and the exception class only, never the user name, the password or the message.
     */
    public static Optional<Identity> validate(IdentityStore store, String username, char[] password) {
        return check(store, username, password).identity();
    }

    /**
     * {@link #validate(IdentityStore, String, char[])} for a login of {@code req} by {@code mechanism}, which it writes
     * on the security audit log ({@link SecurityAudit}): the user name, never the password.
     */
    public static Optional<Identity> validate(IdentityStore store, String username, char[] password,
                                              HttpServletRequest req, String mechanism) {
        return audited(check(store, username, password), req, mechanism, username);
    }

    private static Checked check(IdentityStore store, String username, char[] password) {
        try {
            if (username == null || password == null) return Checked.refused(SecurityAudit.MISSING_CREDENTIALS);
            return Checked.of(store.validate(username, password));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "identity store {0} failed with {1}; the login is refused",
                    store.getClass().getName(), e.getClass().getName());
            return Checked.refused(SecurityAudit.STORE_FAILURE);
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    /** {@link IdentityStore#validate(X509Certificate[])}, with a failing or {@code null}-returning store read as a refusal. */
    public static Optional<Identity> validate(IdentityStore store, X509Certificate[] chain) {
        return check(store, chain).identity();
    }

    /**
     * {@link #validate(IdentityStore, X509Certificate[])} for a login of {@code req} by {@code mechanism}, which it
     * writes on the security audit log; a refused chain is named by the subject of its leaf.
     */
    public static Optional<Identity> validate(IdentityStore store, X509Certificate[] chain, HttpServletRequest req,
                                              String mechanism) {
        String subject = chain == null || chain.length == 0 || chain[0] == null ? null
                : chain[0].getSubjectX500Principal().getName();
        return audited(check(store, chain), req, mechanism, subject);
    }

    private static Checked check(IdentityStore store, X509Certificate[] chain) {
        try {
            if (chain == null || chain.length == 0) return Checked.refused(SecurityAudit.MISSING_CREDENTIALS);
            return Checked.of(store.validate(chain.clone()));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "identity store {0} failed with {1}; the certificate is refused",
                    store.getClass().getName(), e.getClass().getName());
            return Checked.refused(SecurityAudit.STORE_FAILURE);
        }
    }

    private static Optional<Identity> audited(Checked checked, HttpServletRequest req, String mechanism,
                                              String attempted) {
        checked.identity().ifPresentOrElse(
                who -> SecurityAudit.loginSucceeded(req, mechanism, who.name()),
                () -> SecurityAudit.loginFailed(req, mechanism, attempted, checked.refusal()));
        return checked.identity();
    }

    /** What a store answered: the identity ({@code null} when refused), or why there is none. */
    private record Checked(Identity found, String refusal) {
        /** A store that answers {@code null} instead of an empty {@code Optional} refuses too. */
        static Checked of(Optional<Identity> answered) {
            Identity found = Objects.requireNonNullElse(answered, Optional.<Identity>empty()).orElse(null);
            return found == null ? refused(SecurityAudit.INVALID_CREDENTIALS) : new Checked(found, null);
        }

        static Checked refused(String why) {
            return new Checked(null, why);
        }

        Optional<Identity> identity() {
            return Optional.ofNullable(found);
        }
    }
}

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
package io.vidocq.jakartaee.kerckhoffs.cdi;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.security.enterprise.CallerPrincipal;
import jakarta.security.enterprise.credential.RememberMeCredential;
import jakarta.security.enterprise.identitystore.CredentialValidationResult;
import jakarta.security.enterprise.identitystore.RememberMeIdentityStore;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@code @Dependent} remember-me store of the application that counts its creations and its destructions. It knows
 * the token {@code known}, and fails for the token {@code broken}.
 */
@Dependent
public class CountingRememberMeStore implements RememberMeIdentityStore {

    static final AtomicInteger CREATED = new AtomicInteger();
    static final AtomicInteger DESTROYED = new AtomicInteger();

    static void reset() {
        CREATED.set(0);
        DESTROYED.set(0);
    }

    static int alive() {
        return CREATED.get() - DESTROYED.get();
    }

    @PostConstruct
    void init() {
        CREATED.incrementAndGet();
    }

    @PreDestroy
    void destroy() {
        DESTROYED.incrementAndGet();
    }

    @Override
    public CredentialValidationResult validate(RememberMeCredential credential) {
        if ("broken".equals(credential.getToken())) {
            throw new IllegalStateException("the store is broken");
        }
        return "known".equals(credential.getToken())
                ? new CredentialValidationResult(new CallerPrincipal("reza"), Set.of("foo"))
                : CredentialValidationResult.INVALID_RESULT;
    }

    @Override
    public String generateLoginToken(CallerPrincipal callerPrincipal, Set<String> groups) {
        return "known";
    }

    @Override
    public void removeLoginToken(String token) {
        // Nothing is kept.
    }
}

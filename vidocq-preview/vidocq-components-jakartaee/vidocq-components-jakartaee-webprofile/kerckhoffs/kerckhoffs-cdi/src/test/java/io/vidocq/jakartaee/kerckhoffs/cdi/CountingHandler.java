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
import jakarta.security.enterprise.credential.Credential;
import jakarta.security.enterprise.credential.UsernamePasswordCredential;
import jakarta.security.enterprise.identitystore.CredentialValidationResult;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@code @Dependent} identity store handler of the application that counts its creations and its destructions.
 * It validates the caller {@code counted}, and fails for the caller {@code broken}.
 */
@Dependent
public class CountingHandler implements IdentityStoreHandler {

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
    public CredentialValidationResult validate(Credential credential) {
        if (credential instanceof UsernamePasswordCredential up && "broken".equals(up.getCaller())) {
            throw new IllegalStateException("the handler is broken");
        }
        return credential instanceof UsernamePasswordCredential up && "counted".equals(up.getCaller())
                ? new CredentialValidationResult("counted", Set.of("g"))
                : CredentialValidationResult.INVALID_RESULT;
    }
}

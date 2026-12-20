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
package io.vidocq.runtime.it.cyranojavamodule;

import io.vidocq.runtime.core.VidocqBootstrap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.CDI;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A client interface without a scope of its own, made {@code @ApplicationScoped} by its
 * {@code <interface>/mp-rest/scope} key, which the start reads: its client proxy is a class the build wrote, not a
 * {@code java.lang.reflect.Proxy} the container builds at each start with the {@code RUNTIME CODE GENERATION
 * FALLBACK} warning (BUG-20261220-03). The forge-dashboard clients are configured this way.
 */
class ClientScopeFromConfigTest {

    private static final String SCOPE_KEY = GreetingClient.class.getName() + "/mp-rest/scope";

    @AfterEach
    void clearTheKey() {
        System.clearProperty(SCOPE_KEY);
    }

    @Test
    void aClientMadeApplicationScopedAtStartHasAClientProxyWrittenAtBuild() {
        System.setProperty(SCOPE_KEY, ApplicationScoped.class.getName());
        VidocqBootstrap bootstrap = VidocqBootstrap.create().configure().start();
        try {
            Set<Bean<?>> beans = CDI.current().getBeanManager().getBeans(GreetingClient.class, RestClient.LITERAL);
            assertEquals(ApplicationScoped.class, beans.iterator().next().getScope());
            GreetingClient client = CDI.current().select(GreetingClient.class, RestClient.LITERAL).get();
            assertFalse(Proxy.isProxyClass(client.getClass()),
                    () -> "a java.lang.reflect.Proxy built at start: " + client.getClass().getName());
        } finally {
            bootstrap.shutdown();
        }
    }
}

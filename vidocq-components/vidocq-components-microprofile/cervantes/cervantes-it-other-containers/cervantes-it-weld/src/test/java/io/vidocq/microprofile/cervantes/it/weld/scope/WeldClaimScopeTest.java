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
package io.vidocq.microprofile.cervantes.it.weld.scope;

import io.vidocq.microprofile.cervantes.cdi.JsonWebTokenContext;
import io.vidocq.microprofile.cervantes.cdi.internal.ClaimScopeWarning;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import java.io.Serializable;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.jwt.Claim;
import org.eclipse.microprofile.jwt.ClaimValue;
import org.eclipse.microprofile.jwt.Claims;
import org.jboss.weld.environment.se.Weld;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Claims in beans that outlive the request, under Weld (BUG-20261205-55): a warning names them at the start, and a
 * claim in a {@code @SessionScoped} bean stops it, as MicroProfile JWT 2.1 requires. The beans of this package are
 * left out of the discovery of the other tests ({@code beans.xml}): each test adds the ones it is about.
 */
class WeldClaimScopeTest {

    private static Weld weld(Class<?>... beans) {
        return new Weld().disableDiscovery().addBeanClass(JsonWebTokenContext.class).addBeanClasses(beans);
    }

    private static List<String> logAtStart(Class<?>... beans) {
        var messages = new CopyOnWriteArrayList<String>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                messages.add(logRecord.getMessage());
            }

            @Override
            public void flush() {
                // kept in memory
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        Logger logger = Logger.getLogger(ClaimScopeWarning.class.getName());
        logger.addHandler(handler);
        try (var container = weld(beans).initialize()) {
            assertTrue(container.isRunning());
            return messages;
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void aRawClaimInAnApplicationScopedBeanIsNamed() {
        List<String> log = logAtStart(WideBean.class);

        assertEquals(1, log.size(), log::toString);
        assertTrue(log.getFirst().contains(WideBean.class.getName() + "#upn"), log.getFirst());
    }

    /** A REST provider has one instance per application, {@code @Dependent} or not. */
    @Test
    void aRawClaimInARestProviderIsNamed() {
        List<String> log = logAtStart(AuditFilter.class);

        assertEquals(1, log.size(), log::toString);
        assertTrue(log.getFirst().contains("held by the @Provider bean " + AuditFilter.class.getName()),
                log.getFirst());
    }

    @Test
    void theClaimsOfTheCallerAreNot() {
        assertEquals(List.of(), logAtStart(WideLazyBean.class, RequestBean.class));
    }

    @Test
    void aClaimInASessionScopedBeanStopsTheStart() {
        Weld weld = weld(SessionBean.class);

        var refused = assertThrows(DeploymentException.class, weld::initialize);

        assertTrue(refused.getMessage().contains("SessionBean#upn"), refused.getMessage());
    }

    /** BUG-20261205-62. */
    @Test
    void aClaimWithTwoNamesStopsTheStart() {
        Weld weld = weld(TwoNamesBean.class);

        var refused = assertThrows(DeploymentException.class, weld::initialize);

        assertTrue(refused.getMessage().contains("TwoNamesBean#time"), refused.getMessage());
    }

    @Test
    void aClaimNamedTwiceTheSameIsAccepted() {
        try (var container = weld(OneNameBean.class).initialize()) {
            assertTrue(container.isRunning());
        }
    }

    @RequestScoped
    public static class TwoNamesBean {
        @Inject @Claim(value = "exp", standard = Claims.iat) Long time;
    }

    @RequestScoped
    public static class OneNameBean {
        @Inject @Claim("exp") Long byValue;
        @Inject @Claim(standard = Claims.exp) Long byStandard;
        @Inject @Claim(value = "exp", standard = Claims.exp) Long byBoth;
    }

    @ApplicationScoped
    public static class WideBean {
        @Inject @Claim("upn") String upn;
    }

    @ApplicationScoped
    public static class WideLazyBean {
        @Inject @Claim("upn") ClaimValue<String> value;
        @Inject @Claim("upn") jakarta.inject.Provider<String> provider;
    }

    @RequestScoped
    public static class RequestBean {
        @Inject @Claim("upn") String upn;
    }

    @Provider
    @Dependent
    public static class AuditFilter implements ContainerRequestFilter {
        @Inject @Claim("upn") String upn;

        @Override
        public void filter(ContainerRequestContext requestContext) {
            // what it does is not the point
        }
    }

    @SessionScoped
    public static class SessionBean implements Serializable {
        @Inject @Claim("upn") String upn;
    }
}

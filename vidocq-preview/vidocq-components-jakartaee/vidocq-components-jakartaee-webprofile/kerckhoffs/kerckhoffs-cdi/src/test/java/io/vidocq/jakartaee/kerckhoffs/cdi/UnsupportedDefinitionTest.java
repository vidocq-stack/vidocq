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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.security.enterprise.authentication.mechanism.http.OpenIdAuthenticationMechanismDefinition;
import jakarta.security.enterprise.identitystore.DatabaseIdentityStoreDefinition;
import jakarta.security.enterprise.identitystore.LdapIdentityStoreDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A definition of Jakarta Security 4.0 (sections 2.4.4, 3.4.1 and 3.4.2) that Kerckhoffs does not implement is refused,
 * never ignored: no request could be authenticated the way the application asks for (BUG-20261205-03).
 */
class UnsupportedDefinitionTest {

    @OpenIdAuthenticationMechanismDefinition(providerURI = "https://idp.example.com", clientId = "shop")
    @Dependent
    public static class OpenIdApplication {
    }

    @OpenIdAuthenticationMechanismDefinition(providerURI = "https://one.example.com", clientId = "shop")
    @OpenIdAuthenticationMechanismDefinition(providerURI = "https://two.example.com", clientId = "shop",
            qualifiers = SecondRealm.class)
    @Dependent
    public static class TwoProvidersApplication {
    }

    @DatabaseIdentityStoreDefinition(callerQuery = "select password from caller where name = ?")
    @Dependent
    public static class DatabaseApplication {
    }

    @LdapIdentityStoreDefinition(url = "ldap://localhost:33389/")
    @Dependent
    public static class LdapApplication {
    }

    private static void start(Class<?>... beans) {
        var builder = VaubanContainer.builder().addBeanClass(KerckhoffsExtension.class)
                .addBeanClass(IdentityStoreStartCheck.class);
        for (Class<?> bean : beans) builder.addBeanClass(bean);
        builder.build().close();
    }

    private static String refusal(Class<?>... beans) {
        return assertThrows(DeploymentException.class, () -> start(beans)).getMessage();
    }

    @ParameterizedTest
    @ValueSource(classes = {OpenIdApplication.class, TwoProvidersApplication.class})
    void anOpenIdConnectDefinitionIsRefused(Class<?> application) {
        String message = refusal(MemoryApplication.class, application);

        assertTrue(message.contains("@OpenIdAuthenticationMechanismDefinition on " + application.getName()), message);
        assertTrue(message.contains("implements HttpAuthenticationMechanism"), message);
    }

    /** Whatever else the application has: here a BASIC mechanism, which would answer 401 to every caller. */
    @Test
    void aDatabaseDefinitionIsRefused() {
        String message = refusal(BasicApplication.class, DatabaseApplication.class);

        assertTrue(message.contains("@DatabaseIdentityStoreDefinition on " + DatabaseApplication.class.getName()), message);
        assertTrue(message.contains("implements IdentityStore"), message);
    }

    @Test
    void anLdapDefinitionIsRefusedEvenNextToAStoreThatWorks() {
        String message = refusal(BasicApplication.class, MemoryApplication.class, LdapApplication.class);

        assertTrue(message.contains("@LdapIdentityStoreDefinition on " + LdapApplication.class.getName()), message);
        assertTrue(message.contains("implements IdentityStore"), message);
    }

    @Test
    void everyUnsupportedDefinitionIsNamedAtOnce() {
        String message = refusal(OpenIdApplication.class, DatabaseApplication.class, LdapApplication.class);

        for (Class<?> declaring : List.of(OpenIdApplication.class, DatabaseApplication.class, LdapApplication.class)) {
            assertTrue(message.contains("Definition on " + declaring.getName()), message);
        }
    }
}

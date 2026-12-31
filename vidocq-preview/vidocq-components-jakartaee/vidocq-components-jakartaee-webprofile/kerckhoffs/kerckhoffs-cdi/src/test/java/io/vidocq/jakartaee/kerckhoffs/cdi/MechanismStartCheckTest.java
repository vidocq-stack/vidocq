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
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Singleton;
import jakarta.security.enterprise.AuthenticationStatus;
import jakarta.security.enterprise.CallerPrincipal;
import jakarta.security.enterprise.authentication.mechanism.http.BasicAuthenticationMechanismDefinition;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;
import jakarta.security.enterprise.authentication.mechanism.http.HttpMessageContext;
import jakarta.security.enterprise.authentication.mechanism.http.RememberMe;
import jakarta.security.enterprise.credential.RememberMeCredential;
import jakarta.security.enterprise.identitystore.CredentialValidationResult;
import jakarta.security.enterprise.identitystore.RememberMeIdentityStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An application whose every request would fail does not start (BUG-20261205-04): several mechanisms that nothing
 * chooses between (Jakarta Security 4.0, section 2.2.1), or {@code @RememberMe} without a store (section 2.4.6).
 */
class MechanismStartCheckTest {

    @RequestScoped
    public static class OwnMechanism implements HttpAuthenticationMechanism {
        @Override
        public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                    HttpMessageContext context) {
            return AuthenticationStatus.NOT_DONE;
        }
    }

    @Alternative
    @Priority(1)
    @ApplicationScoped
    public static class PreferredMechanism extends OwnMechanism {
    }

    @RememberMe
    @ApplicationScoped
    public static class RememberingMechanism extends OwnMechanism {
    }

    /** {@code @RememberMe} is {@code @Inherited}. */
    @ApplicationScoped
    public static class InheritingMechanism extends RememberingMechanism {
    }

    @ApplicationScoped
    public static class ChoosingHandler implements HttpAuthenticationMechanismHandler {
        @Override
        public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                    HttpMessageContext context) {
            return AuthenticationStatus.NOT_DONE;
        }
    }

    @ApplicationScoped
    public static class TokenStore implements RememberMeIdentityStore {
        @Override
        public CredentialValidationResult validate(RememberMeCredential credential) {
            return CredentialValidationResult.INVALID_RESULT;
        }

        @Override
        public String generateLoginToken(CallerPrincipal callerPrincipal, Set<String> groups) {
            return "token";
        }

        @Override
        public void removeLoginToken(String token) {
            // Nothing is kept.
        }
    }

    @ApplicationScoped
    public static class OtherTokenStore extends TokenStore {
    }

    @BasicAuthenticationMechanismDefinition(realmName = "second realm", qualifiers = SecondRealm.class)
    @Dependent
    public static class OneQualifiedApplication {
    }

    /**
     * What a Vidocq application gets for {@link OneQualifiedApplication}: Vauban's annotation processor cannot load the
     * qualifier it is compiling, and records the bean a second time, without it.
     */
    public static class RecordedTwice implements BuildCompatibleExtension {
        @Synthesis
        public void again(SyntheticComponents components) {
            components.addBean(HttpAuthenticationMechanism.class).type(HttpAuthenticationMechanism.class)
                    .scope(Singleton.class).withParam("realmName", "second realm")
                    .createWith(BasicMechanismCreator.class);
        }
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

    @Test
    void twoDefinitionsThatNothingChoosesBetweenAreRefused() {
        String message = refusal(BasicApplication.class, FormApplication.class);

        assertTrue(message.contains("@BasicAuthenticationMechanismDefinition on " + BasicApplication.class.getName()), message);
        assertTrue(message.contains("@FormAuthenticationMechanismDefinition on " + FormApplication.class.getName()), message);
        assertTrue(message.contains("HttpAuthenticationMechanismHandler"), message);
    }

    @Test
    void aDefinitionNextToAMechanismOfTheApplicationIsRefused() {
        String message = refusal(CustomFormApplication.class, OwnMechanism.class);

        assertTrue(message.contains("@CustomFormAuthenticationMechanismDefinition on " + CustomFormApplication.class.getName()),
                message);
        assertTrue(message.contains(OwnMechanism.class.getName()), message);
    }

    /** Section 2.2.1: more than one mechanism, "irrespective of any qualifiers" they have. */
    @Test
    void qualifiersDoNotChooseAMechanism() {
        String message = refusal(QualifiedMechanismsApplication.class);

        assertTrue(message.contains(QualifiedMechanismsApplication.class.getName()), message);
    }

    @Test
    void aHandlerOfTheApplicationMayHaveSeveralMechanisms() {
        assertDoesNotThrow(() -> start(BasicApplication.class, OwnMechanism.class, ChoosingHandler.class));
    }

    @Test
    void oneDefinitionIsOneMechanismHoweverManyBeansItHas() {
        assertDoesNotThrow(() -> start(OneQualifiedApplication.class, RecordedTwice.class));
    }

    /** The ambiguous resolution rules of CDI apply (section 2.2.1). */
    @Test
    void anAlternativeReplacesTheOtherMechanisms() {
        assertDoesNotThrow(() -> start(BasicApplication.class, OwnMechanism.class, PreferredMechanism.class));
    }

    @ParameterizedTest
    @ValueSource(classes = {RememberingMechanism.class, InheritingMechanism.class})
    void rememberMeWithoutAStoreIsRefused(Class<?> mechanism) {
        String message = refusal(mechanism);

        assertTrue(message.contains("@RememberMe of " + mechanism.getName()), message);
        assertTrue(message.contains("no bean implements RememberMeIdentityStore"), message);
    }

    @Test
    void rememberMeWithTwoStoresIsRefused() {
        String message = refusal(RememberingMechanism.class, TokenStore.class, OtherTokenStore.class);

        assertTrue(message.contains("several beans implement RememberMeIdentityStore"), message);
    }

    @Test
    void aHandlerDoesNotSpareTheStoreOfRememberMe() {
        String message = refusal(RememberingMechanism.class, OwnMechanism.class, ChoosingHandler.class);

        assertTrue(message.contains("@RememberMe of " + RememberingMechanism.class.getName()), message);
        assertFalse(message.contains(OwnMechanism.class.getName()), message);
    }

    @Test
    void rememberMeWithItsStoreStarts() {
        assertDoesNotThrow(() -> start(RememberingMechanism.class, TokenStore.class));
    }

    /** A mechanism an alternative replaces is never called: its store is not asked for. */
    @Test
    void rememberMeOfAReplacedMechanismNeedsNoStore() {
        assertDoesNotThrow(() -> start(RememberingMechanism.class, PreferredMechanism.class));
    }
}

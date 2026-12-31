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
package io.vidocq.microprofile.cervantes.cdi;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Inject;
import org.eclipse.microprofile.jwt.Claim;
import org.eclipse.microprofile.jwt.ClaimValue;
import org.eclipse.microprofile.jwt.Claims;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Claim} whose {@code value} and {@code standard} name two claims is refused (BUG-20261205-62). MicroProfile
 * JWT 2.1 and 2.2, "Injection of JsonWebToken claims via Raw Type, ...": "implementations are required to throw a
 * {@code DeploymentException} when detecting the ambiguous use of a {@code @Claim} qualifier that includes inconsistent
 * non-default values for both the value and standard elements".
 */
class ClaimNameTest {

    @TempDir
    Path output;

    private static VaubanContainerBuilder deployment(Class<?> bean) {
        return VaubanContainer.builder()
                .addBeanClass(CervantesClaimExtension.class)
                .addBeanClass(JsonWebTokenContext.class)
                .addBeanClass(bean);
    }

    static Stream<Arguments> twoNames() {
        return Stream.of(
                Arguments.of(InField.class, "#time"),
                Arguments.of(InClaimValue.class, "#time"),
                Arguments.of(InLookup.class, "#time"),
                Arguments.of(InConstructor.class, "#<init>("),
                Arguments.of(InInitializer.class, "#init("));
    }

    @ParameterizedTest
    @MethodSource("twoNames")
    void twoNamesForOneClaimStopTheStart(Class<?> bean, String site) {
        var deployment = deployment(bean);

        var refused = assertThrows(DeploymentException.class, deployment::build);

        assertNames(bean, site, refused.getMessage());
    }

    private static void assertNames(Class<?> bean, String site, String message) {
        assertTrue(message.contains(bean.getName() + site), message);
        assertTrue(message.contains("value = \"exp\", standard = iat"), message);
    }

    /** A build freezes nothing for such an application, so the start runs the extension, which refuses it. */
    @Test
    void aBuildDoesNotFreezeThem() {
        var outcome = deployment(InField.class).freezeExtensions(output);

        assertFalse(outcome.frozen());
        assertNames(InField.class, "#time", outcome.reason());
    }

    @Test
    void oneNameInEitherMemberOrTheSameInBothIsAccepted() {
        try (var container = deployment(Consistent.class).build()) {
            assertTrue(container.isRunning());
        }
    }

    @RequestScoped
    public static class InField {
        @Inject @Claim(value = "exp", standard = Claims.iat) Long time;
    }

    @RequestScoped
    public static class InClaimValue {
        @Inject @Claim(value = "exp", standard = Claims.iat) ClaimValue<Long> time;
    }

    @RequestScoped
    public static class InLookup {
        @Inject @Claim(value = "exp", standard = Claims.iat) Instance<Long> time;
    }

    @RequestScoped
    public static class InConstructor {
        Long time;

        InConstructor() {
            // for the client proxy
        }

        @Inject
        InConstructor(@Claim(value = "exp", standard = Claims.iat) Long time) {
            this.time = time;
        }
    }

    @RequestScoped
    public static class InInitializer {
        Long time;

        @Inject
        void init(@Claim(value = "exp", standard = Claims.iat) Long time) {
            this.time = time;
        }
    }

    @RequestScoped
    public static class Consistent {
        @Inject @Claim("exp") Long byValue;
        @Inject @Claim(standard = Claims.exp) Long byStandard;
        @Inject @Claim(value = "exp", standard = Claims.exp) Long byBoth;
        @Inject @Claim(value = "exp", standard = Claims.UNKNOWN) Long byValueAndTheDefault;
        @Inject @Claim(value = "", standard = Claims.exp) Long byStandardAndTheDefault;
    }
}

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
package io.vidocq.jakartaee.vauban.resources;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.jakartaee.vauban.naming.JavaNaming;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The {@code unbound} policy at the injection itself: {@code null} injects null, {@code fail} fails. */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourceNullInjectionTest {

    @BeforeEach
    void installFactory() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
    }

    @AfterEach
    void reset() {
        ResourceUnbound.reset();
        System.clearProperty(ResourceUnbound.PROPERTY);
        JavaNaming.uninstall();
    }

    private static VaubanContainerBuilder deployment() {
        return VaubanContainer.builder()
                .scanClasspath()
                .addBeanClass(TestNames.class)
                .addBeanClass(OrdersDataSource.class)
                .addBeanClass(AuditDataSource.class)
                .addBeanClass(UnboundResourceBean.class);
    }

    private static DataSource named(String name) {
        return CDI.current().select(DataSource.class, NamedLiteral.of(name)).get();
    }

    @Test
    void nullModeInjectsNullForAnUnboundNameAndKeepsTheBoundOnes() {
        ResourceUnbound.publish("null");

        try (VaubanContainer container = deployment().build()) {
            var bean = container.select(UnboundResourceBean.class);
            assertNull(bean.absent, "an unbound name injects null in null mode");
            assertSame(named("orders"), bean.orders, "a bound name still injects in null mode");
        }
    }

    @Test
    void theSystemPropertyAloneSwitchesToNullMode() {
        System.setProperty(ResourceUnbound.PROPERTY, "null");

        try (VaubanContainer container = deployment().build()) {
            assertNull(container.select(UnboundResourceBean.class).absent);
        }
    }

    @Test
    void failModeStillRefusesTheStart() {
        VaubanContainerBuilder start = deployment();
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains("java:comp/env/jdbc/absent"),
                "the failure names the unbound name: " + failure.getMessage());
    }

    @Test
    void anUnknownValueFailsTheStart() {
        System.setProperty(ResourceUnbound.PROPERTY, "maybe");

        VaubanContainerBuilder start = deployment();
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains(ResourceUnbound.PROPERTY),
                "the failure names the property: " + failure.getMessage());
    }
}

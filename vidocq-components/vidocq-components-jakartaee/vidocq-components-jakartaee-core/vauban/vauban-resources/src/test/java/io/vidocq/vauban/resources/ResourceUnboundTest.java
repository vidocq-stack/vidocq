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
package io.vidocq.vauban.resources;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.naming.JavaNaming;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A {@code @Resource} name nothing binds fails the start, as an unsatisfied injection point would. */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourceUnboundTest {

    @BeforeEach
    void installFactory() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
    }

    @AfterEach
    void uninstallFactory() {
        JavaNaming.uninstall();
    }

    @Test
    void anUnboundNameFailsTheStart() {
        var builder = VaubanContainer.builder()
                .scanClasspath()
                .addBeanClass(TestNames.class)
                .addBeanClass(OrdersDataSource.class)
                .addBeanClass(AuditDataSource.class)
                .addBeanClass(MissingResourceBean.class);

        var failure = assertThrows(RuntimeException.class, builder::build);

        assertTrue(failure.getMessage().contains("java:comp/env/jdbc/missing"),
                "the failure names the unbound name: " + failure.getMessage());
    }
}

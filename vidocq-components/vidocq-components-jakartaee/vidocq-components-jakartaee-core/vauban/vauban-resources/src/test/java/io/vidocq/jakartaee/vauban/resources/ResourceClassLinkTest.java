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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.jakartaee.vauban.naming.JavaNaming;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A class-level {@code @Resource} may link to a name a {@code JndiNameProvider} answers, such as a pool or the
 * platform default data source: the start checks the link as a lookup resolves it (BUG-20261230-75).
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourceClassLinkTest {

    @BeforeEach
    void installFactory() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
    }

    @AfterEach
    void uninstallFactory() {
        JavaNaming.uninstall();
    }

    private static VaubanContainerBuilder deployment(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().scanClasspath()
                .addBeanClass(OrdersDataSource.class)
                .addBeanClass(ProvidedLinkBean.class);
        for (Class<?> type : classes) {
            builder.addBeanClass(type);
        }
        return builder;
    }

    @Test
    void aClassLevelReferenceToANameAProviderAnswersIsBound() throws Exception {
        try (var _ = deployment(ProvidedNames.class).build()) {
            assertSame(CDI.current().select(DataSource.class, NamedLiteral.of("orders")).get(),
                    new InitialContext().lookup("java:comp/env/jdbc/provided-alias"));
        }
    }

    @Test
    void aClassLevelReferenceToANameNothingAnswersStillFailsTheStart() {
        VaubanContainerBuilder builder = deployment();

        // a container that starts is a failure of the test: it is not closed
        var failure = assertThrows(RuntimeException.class, builder::build);

        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("java:comp/env/jdbc/provided-alias"), messages.toString());
        assertTrue(messages.toString().contains(ProvidedNames.PROVIDED), messages.toString());
    }
}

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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.naming.JavaNaming;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The {@code @Resource} sites of a bean are injected with what the {@code java:} name answers in the running
 * container, and a class-level reference is bound as a link of the component environment.
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourceInjectionTest {

    private VaubanContainer container;

    @BeforeEach
    void start() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
        container = VaubanContainer.builder()
                .scanClasspath()
                .addBeanClass(TestNames.class)
                .addBeanClass(OrdersDataSource.class)
                .addBeanClass(AuditDataSource.class)
                .addBeanClass(ResourceBean.class)
                .addBeanClass(ClassLevelBean.class)
                .build();
    }

    @AfterEach
    void stop() {
        container.close();
        JavaNaming.uninstall();
    }

    private static DataSource named(String name) {
        return CDI.current().select(DataSource.class, NamedLiteral.of(name)).get();
    }

    @Test
    void aFieldWithLookupIsInjected() {
        assertSame(named("orders"), CDI.current().select(ResourceBean.class).get().orders);
    }

    @Test
    void aFieldWithANameIsInjected() {
        assertSame(named("audit"), CDI.current().select(ResourceBean.class).get().audit);
    }

    @Test
    void aFieldWithTheDerivedDefaultNameIsInjected() {
        assertSame(named("orders"), CDI.current().select(ResourceBean.class).get().byConvention);
    }

    @Test
    void aSetterIsInjected() {
        assertSame(named("orders"), CDI.current().select(ResourceBean.class).get().setter());
    }

    @Test
    void aSetterWithoutANameIsInjectedByItsPropertyName() {
        assertSame(named("orders"), CDI.current().select(ResourceBean.class).get().property());
    }

    @Test
    void aStaticFieldIsLeftAlone() {
        assertNull(ResourceBean.staticField);
    }

    @Test
    void aClassLevelReferenceIsBoundAsALink() throws Exception {
        assertSame(named("orders"), new InitialContext().lookup("java:comp/env/jdbc/alias"));
    }
}

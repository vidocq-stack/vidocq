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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.cdi.vauban.HuygensCdiExtension;
import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.naming.JavaNaming;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.concurrent.TimeUnit;
import javax.naming.InitialContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The definitions' names as an application sees them (PLAN.md point 2): the factory
 * installed as the JVM default, the names answered by a container whose beans the
 * Huygens build compatible extension produces — a definition with qualifiers and a
 * JNDI-only one, looked up under their {@code name}.
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class DefinitionNamesLookupTest {

    @BeforeAll
    static void installTheFactory() {
        assertTrue(JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader()),
                "nothing else chose a factory in this JVM");
    }

    @AfterAll
    static void uninstallTheFactory() {
        JavaNaming.uninstall();
    }

    @Test
    void theDefinitionNamesAnswerTheirBeans() throws Exception {
        var builder = VaubanContainer.builder()
                .addBeanClass(HuygensCdiExtension.class)
                .addBeanClass(DefinedResourcesApplication.class)
                .addBeanClass(TestQualifier.class)
                .addBeanClass(DefinitionNames.class)
                .addBeanClass(ConcurrencyNames.class);
        // DefaultNamingService is package-private in vauban-naming: the container instantiates it
        // through that module's generated provider, the way the runtime bean scan does.
        builder.addBeanClass(Class.forName("io.vidocq.vauban.naming.DefaultNamingService"));
        try (var _ = builder.build()) {
            var context = new InitialContext();

            var qualified = assertInstanceOf(ManagedExecutorService.class,
                    context.lookup("java:module/concurrent/QualifiedExecutor"));
            assertEquals("qualified", qualified.submit(() -> "qualified").get(5, TimeUnit.SECONDS),
                    "the looked-up executor of a qualified definition runs tasks");

            var jndiOnly = assertInstanceOf(ManagedExecutorService.class,
                    context.lookup("java:module/concurrent/JndiOnlyExecutor"));
            assertEquals("jndi-only", jndiOnly.submit(() -> "jndi-only").get(5, TimeUnit.SECONDS),
                    "the looked-up executor of a JNDI-only definition runs tasks");
        }
    }
}

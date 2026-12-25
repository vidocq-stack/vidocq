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
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import java.util.concurrent.TimeUnit;
import javax.naming.InitialContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The {@code java:comp/Default*} names as an application sees them: the factory installed as the
 * JVM default, the names answered by a container whose beans the Huygens build compatible
 * extension produces — the same machinery the naming extension drives in the assembled runtime.
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ConcurrencyNamesLookupTest {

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
    void theDefaultNamesAnswerTheHuygensBeans() throws Exception {
        var builder = VaubanContainer.builder()
                .addBeanClass(HuygensCdiExtension.class)
                .addBeanClass(ConcurrencyNames.class);
        // DefaultNamingService is package-private in vauban-naming: the container instantiates it
        // through that module's generated provider, the way the runtime bean scan does.
        builder.addBeanClass(Class.forName("io.vidocq.vauban.naming.DefaultNamingService"));
        try (var _ = builder.build()) {
            var context = new InitialContext();

            var executor = assertInstanceOf(ManagedExecutorService.class,
                    context.lookup("java:comp/DefaultManagedExecutorService"));
            assertEquals("ok", executor.submit(() -> "ok").get(5, TimeUnit.SECONDS),
                    "the looked-up executor runs tasks");

            var scheduled = assertInstanceOf(ManagedScheduledExecutorService.class,
                    context.lookup("java:comp/DefaultManagedScheduledExecutorService"));
            assertEquals("later", scheduled.schedule(() -> "later", 10, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS));

            assertInstanceOf(ManagedThreadFactory.class, context.lookup("java:comp/DefaultManagedThreadFactory"));
            assertInstanceOf(ContextService.class, context.lookup("java:comp/DefaultContextService"));
        }
    }
}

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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.cdi.vauban.HuygensCdiExtension;
import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.naming.JavaNaming;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The {@code executor} attribute of {@code @Asynchronous} end to end (PLAN.md
 * point 2): the method whose attribute names a definition runs on that definition's
 * executor — proven by the context treatments of its {@code context} reference,
 * which the default executor does not have.
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class AsynchronousNamedExecutorTest {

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
    void anAsynchronousMethodRunsOnTheExecutorItsAttributeNames() throws Exception {
        var builder = VaubanContainer.builder()
                .addBeanClass(HuygensCdiExtension.class)
                .addBeanClass(NamedExecutorApplication.class)
                .addBeanClass(NamedExecutorBean.class)
                .addBeanClass(RequestProbe.class)
                .addBeanClass(DefinitionNames.class)
                .addBeanClass(ConcurrencyNames.class);
        // DefaultNamingService is package-private in vauban-naming: the container instantiates it
        // through that module's generated provider, the way the runtime bean scan does.
        builder.addBeanClass(Class.forName("io.vidocq.vauban.naming.DefaultNamingService"));
        try (var container = builder.build()) {
            var bean = container.select(NamedExecutorBean.class);
            var requestContext = container.requestContext();
            requestContext.activate();
            try {
                String requestId = container.select(RequestProbe.class).id();

                assertEquals("active:" + requestId, bean.onDefaultExecutor().get(5, TimeUnit.SECONDS),
                        "the default executor propagates the request context");
                assertEquals("none", bean.onNamedExecutor().get(5, TimeUnit.SECONDS),
                        "the named executor clears the CDI context: the call ran on it, not on the default");
            } finally {
                requestContext.deactivate();
            }
        }
    }
}

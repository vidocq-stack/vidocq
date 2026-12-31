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
package io.vidocq.microprofile.heisenberg.cdi.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.microprofile.heisenberg.cdi.internal.InterceptorPriorityConfigTest.Between;
import io.vidocq.microprofile.heisenberg.cdi.internal.InterceptorPriorityConfigTest.Early;
import io.vidocq.microprofile.heisenberg.cdi.internal.InterceptorPriorityConfigTest.FailingBean;
import io.vidocq.microprofile.heisenberg.internal.ConfigResolver;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MP Fault Tolerance 4.1, "Fault Tolerance Interceptor(s)": {@code mp.fault.tolerance.interceptor.priority} is read
 * once, when the application starts. A build that froze the build compatible extensions (Vidocq/vauban#288) must
 * leave that to the start: the key an application starts with applies, and without a key the interceptor keeps its
 * priority 4010, whatever the build machine's configuration said.
 *
 * <p>{@link InterceptorPriorityExtension} asks {@code ExtensionPhase.isBuildTime()}, so Vauban records it as the one
 * extension to run again at start, while {@link HeisenbergExtension}, which depends on the classes only, stays
 * frozen. The scenario is that of {@link InterceptorPriorityConfigTest}, started from the record a build froze.
 */
class InterceptorPriorityAtStartTest {

    private static final String PRIORITY = "mp.fault.tolerance.interceptor.priority";
    private static final int CONFIGURED = 5000;
    private static final int ATTEMPTS = 4;

    @TempDir
    Path output;

    private VaubanContainer container;

    @BeforeEach
    void reset() {
        Early.CALLS.set(0);
        Between.CALLS.set(0);
        FailingBean.CALLS.set(0);
        System.clearProperty(PRIORITY);
        ConfigResolver.configurationChanged();
    }

    @AfterEach
    void restore() {
        if (container != null) {
            container.close();
        }
        System.clearProperty(PRIORITY);
        ConfigResolver.configurationChanged();
    }

    /** What a deployment has: both extensions, the interceptor, the state registries, and the loader of a start. */
    private VaubanContainerBuilder deployment() {
        return VaubanContainer.builder()
                .classLoader(outputLoader())
                .addBeanClass(HeisenbergExtension.class)
                .addBeanClass(InterceptorPriorityExtension.class)
                .addBeanClass(FaultToleranceInterceptor.class)
                .addBeanClass(StateRegistryBean.class)
                .addBeanClass(BulkheadStateRegistryBean.class)
                .addBeanClass(Early.class)
                .addBeanClass(Between.class)
                .addBeanClass(FailingBean.class);
    }

    /** The loader of a start: the build's output first, where a record is, then the classes of this test. */
    private ClassLoader outputLoader() {
        try {
            return new URLClassLoader(new URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The build of a frozen application, on a build machine that has no key. */
    private void freeze() {
        var outcome = deployment().freezeExtensions(output);
        assertTrue(outcome.frozen(), outcome.reason());
    }

    private FailingBean start() {
        container = deployment().build();
        return container.select(FailingBean.class);
    }

    @Test
    void theKeySetAtStartAppliesWhenTheStartReadsAFrozenRecord() {
        freeze();
        System.setProperty(PRIORITY, String.valueOf(CONFIGURED));
        ConfigResolver.configurationChanged();
        FailingBean bean = start();

        assertTrue(container.extensionsAtStart().frozen(), "frozen");
        assertEquals(List.of(InterceptorPriorityExtension.class.getName()), container.extensionsAtStart().ranAtStart(),
                "the priority extension alone runs again at start");
        assertThrows(IllegalStateException.class, bean::call);
        assertEquals(ATTEMPTS, FailingBean.CALLS.get(), "the method is retried: Fault Tolerance applies");
        assertEquals(1, Between.CALLS.get(),
                "an interceptor of priority 4500 runs once, before the Fault Tolerance interceptor configured at "
                        + CONFIGURED + "; " + ATTEMPTS + " means the key of the start was ignored");
    }

    @Test
    void withoutAKeyAFrozenRecordKeepsTheDefaultPriority() {
        freeze();
        FailingBean bean = start();

        assertTrue(container.extensionsAtStart().frozen(), "frozen");
        assertThrows(IllegalStateException.class, bean::call);
        assertEquals(ATTEMPTS, FailingBean.CALLS.get(), "the method is retried: Fault Tolerance applies");
        assertEquals(ATTEMPTS, Between.CALLS.get(),
                "an interceptor of priority 4500 runs once per attempt, after the Fault Tolerance interceptor at 4010");
    }
}

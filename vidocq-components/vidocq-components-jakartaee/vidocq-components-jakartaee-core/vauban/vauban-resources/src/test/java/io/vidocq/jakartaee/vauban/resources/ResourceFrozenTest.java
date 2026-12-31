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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.jakartaee.vauban.core.extensions.FrozenExtensions;
import io.vidocq.jakartaee.vauban.naming.JavaNaming;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.CDI;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The record {@code vidocq:generate} writes at build — the goal delegates to
 * {@link VaubanContainerBuilder#freezeExtensions}, through the vauban-maven-plugin's {@code ExtensionFreezer}.
 * A start that loads the record runs no extension: the {@code @Resource} sites are injected from what the build
 * recorded, and a name nothing binds still fails the start.
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourceFrozenTest {

    @TempDir
    Path output;

    private static final List<Class<?>> DEPLOYMENT = List.of(
            TestNames.class, OrdersDataSource.class, AuditDataSource.class,
            ResourceBean.class, ClassLevelBean.class);

    @BeforeEach
    void installFactory() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
    }

    @AfterEach
    void uninstallFactory() {
        JavaNaming.uninstall();
    }

    /** The loader of a start: the build's output first, where the record is, then the classes of this test. */
    private ClassLoader outputLoader() {
        try {
            return new URLClassLoader(new URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    private VaubanContainerBuilder deployment(List<Class<?>> classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().classLoader(outputLoader()).scanClasspath();
        classes.forEach(builder::addBeanClass);
        return builder;
    }

    private static DataSource named(String name) {
        return CDI.current().select(DataSource.class, NamedLiteral.of(name)).get();
    }

    @Test
    void aFrozenStartInjectsFromTheRecordWithoutRunningTheExtension() throws Exception {
        FrozenExtensions.Outcome outcome = deployment(DEPLOYMENT).freezeExtensions(output);

        assertTrue(outcome.frozen(), outcome.reason());
        assertTrue(Files.isRegularFile(output.resolve(FrozenExtensions.PATH)));

        try (VaubanContainer container = deployment(DEPLOYMENT).build()) {
            assertTrue(container.extensionsAtStart().frozen());
            assertEquals(List.of(ResourcesExtension.class.getName()),
                    container.extensionsAtStart().frozenAtBuild());
            assertEquals(List.of(), container.extensionsAtStart().ranAtStart());

            var bean = container.select(ResourceBean.class);
            assertSame(named("orders"), bean.orders);
            assertSame(named("audit"), bean.audit);
            assertSame(named("orders"), bean.byConvention);
            assertSame(named("orders"), bean.setter());
            assertSame(named("orders"), new InitialContext().lookup("java:comp/env/jdbc/alias"));
        }
    }

    @Test
    void aFrozenStartStillFailsOnANameNothingBinds() {
        List<Class<?>> deployment = List.of(
                TestNames.class, OrdersDataSource.class, AuditDataSource.class, MissingResourceBean.class);
        FrozenExtensions.Outcome outcome = deployment(deployment).freezeExtensions(output);
        assertTrue(outcome.frozen(), outcome.reason());

        VaubanContainerBuilder start = deployment(deployment);
        var failure = assertThrows(RuntimeException.class, start::build);

        assertTrue(mentions(failure, "java:comp/env/jdbc/missing"),
                "the failure names the unbound name: " + failure);
    }

    /** Whether the failure or one of its causes names the text. */
    private static boolean mentions(Throwable failure, String text) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(text)) {
                return true;
            }
        }
        return false;
    }
}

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
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.nio.file.Path;
import java.util.List;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A {@code @Resource} site that gives no name gets the platform default resource of its type when nothing binds
 * its derived name (Jakarta EE Platform 11 §5.10, §5.11, §5.19, §5.21).
 */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class ResourcePlatformDefaultTest {

    private static final String DERIVED = "java:comp/env/io.vidocq.jakartaee.vauban.resources.TypeOnlyBean/byFieldType";
    private static final String PLATFORM_DEFAULT = "java:comp/DefaultDataSource";

    @TempDir
    Path output;

    @BeforeEach
    void installFactory() {
        JavaNaming.installAsDefault(Thread.currentThread().getContextClassLoader());
    }

    @AfterEach
    void reset() {
        ResourceUnbound.reset();
        JavaNaming.uninstall();
    }

    /** The data sources and the names of the tests, without the platform default. */
    private VaubanContainerBuilder deployment(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder().classLoader(outputLoader()).scanClasspath()
                .addBeanClass(TestNames.class)
                .addBeanClass(OrdersDataSource.class)
                .addBeanClass(AuditDataSource.class);
        for (Class<?> type : classes) {
            builder.addBeanClass(type);
        }
        return builder;
    }

    /** The loader of a start: the build's output first, where the record of a frozen build is. */
    private ClassLoader outputLoader() {
        try {
            return new URLClassLoader(new URL[] {output.toUri().toURL()}, getClass().getClassLoader());
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static DataSource named(String name) {
        return CDI.current().select(DataSource.class, NamedLiteral.of(name)).get();
    }

    @Test
    void aFieldWithoutANameGetsTheDefaultOfItsType() {
        try (VaubanContainer container = deployment(DefaultNames.class, TypeOnlyBean.class).build()) {
            assertSame(named("audit"), container.select(TypeOnlyBean.class).byFieldType);
        }
    }

    @Test
    void theTypeTheAnnotationDeclaresWinsOverTheFieldType() {
        try (VaubanContainer container = deployment(DefaultNames.class, TypeOnlyBean.class).build()) {
            assertSame(named("audit"), container.select(TypeOnlyBean.class).byDeclaredType);
        }
    }

    @Test
    void aSetterWithoutANameGetsTheDefaultOfItsParameterType() {
        try (VaubanContainer container = deployment(DefaultNames.class, TypeOnlyBean.class).build()) {
            assertSame(named("audit"), container.select(TypeOnlyBean.class).bySetter());
        }
    }

    @Test
    void aBoundDerivedNameWinsOverTheDefault() {
        try (VaubanContainer container = deployment(DefaultNames.class, ResourceBean.class).build()) {
            assertSame(named("orders"), container.select(ResourceBean.class).byConvention);
        }
    }

    @Test
    void aDerivedNameAnotherProviderAnswersWinsOverTheDefault() {
        try (VaubanContainer container =
                deployment(DefaultNames.class, DerivedNameProvider.class, TypeOnlyBean.class).build()) {
            assertSame(named("orders"), container.select(TypeOnlyBean.class).byFieldType);
            assertSame(named("audit"), container.select(TypeOnlyBean.class).byDeclaredType);
        }
    }

    @Test
    void aDerivedNameAnotherProviderAnswersNeedsNoBoundDefault() throws Exception {
        ResourceUnbound.publish("null"); // the other sites of the bean have no default here
        try (var _ = deployment(DerivedNameProvider.class, TypeOnlyBean.class).build()) {
            assertSame(named("orders"), new InitialContext().lookup(DERIVED));
        }
    }

    @Test
    void aLookupOfTheDerivedNameAnswersTheDefaultToo() throws Exception {
        try (var _ = deployment(DefaultNames.class, TypeOnlyBean.class).build()) {
            assertSame(named("audit"), new InitialContext().lookup(DERIVED));
        }
    }

    @Test
    void anUnboundDefaultFailsTheStartNamingBothNames() {
        VaubanContainerBuilder start = deployment(TypeOnlyBean.class);
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains(DERIVED), failure.getMessage());
        assertTrue(failure.getMessage().contains(PLATFORM_DEFAULT), failure.getMessage());
    }

    @Test
    void anUnboundDefaultInjectsNullInNullMode() {
        ResourceUnbound.publish("null");
        try (VaubanContainer container = deployment(TypeOnlyBean.class).build()) {
            assertNull(container.select(TypeOnlyBean.class).byFieldType);
        }
    }

    @Test
    void anUnboundExplicitNameNeverGetsTheDefault() {
        VaubanContainerBuilder start = deployment(DefaultNames.class, NamedOnlyBean.class);
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains("java:comp/env/jdbc/typo"), failure.getMessage());
    }

    @Test
    void aTypeWithoutAPlatformDefaultKeepsItsDerivedName() {
        VaubanContainerBuilder start = deployment(DefaultNames.class, OtherTypeBean.class);
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains("java:comp/env/io.vidocq.jakartaee.vauban.resources.OtherTypeBean/task"),
                failure.getMessage());
    }

    @Test
    void aFrozenStartGetsTheDefaultFromTheRecord() {
        FrozenExtensions.Outcome outcome =
                deployment(DefaultNames.class, TypeOnlyBean.class).freezeExtensions(output);
        assertTrue(outcome.frozen(), outcome.reason());

        try (VaubanContainer container = deployment(DefaultNames.class, TypeOnlyBean.class).build()) {
            assertTrue(container.extensionsAtStart().frozen());
            assertEquals(List.of(), container.extensionsAtStart().ranAtStart());
            var bean = container.select(TypeOnlyBean.class);
            assertSame(named("audit"), bean.byFieldType);
            assertSame(named("audit"), bean.byDeclaredType);
            assertSame(named("audit"), bean.bySetter());
        }
    }

    @Test
    void aFrozenStartStillFailsWhenTheDefaultIsUnbound() {
        FrozenExtensions.Outcome outcome = deployment(TypeOnlyBean.class).freezeExtensions(output);
        assertTrue(outcome.frozen(), outcome.reason());

        VaubanContainerBuilder start = deployment(TypeOnlyBean.class);
        var failure = assertThrows(RuntimeException.class, start::build);
        assertTrue(failure.getMessage().contains(PLATFORM_DEFAULT), failure.getMessage());
    }
}

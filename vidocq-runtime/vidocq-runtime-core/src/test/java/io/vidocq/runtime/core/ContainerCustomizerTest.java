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
package io.vidocq.runtime.core;

import io.vidocq.runtime.spi.ContainerCustomizer;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an extension adds before the container starts, and the container it reads once it started, through the types of
 * the SPI alone: Vauban is reached only by asking for it (Vidocq/vidocq#1175).
 */
class ContainerCustomizerTest {

    @Test
    void aHostBeanIsTheInstanceItsFactoryCreates() {
        Holder holder = new Holder();
        VaubanContainerBuilder builder = VaubanContainer.builder();
        ContainerCustomizer customizer = new VaubanContainerCustomizer(builder);

        assertSame(customizer, customizer.addHostBean(Holder.class, () -> holder));
        try (VaubanContainer container = builder.build()) {
            assertSame(holder, container.select(Holder.class));
        }
    }

    @Test
    void aSyntheticArchiveClassIsABeanWithoutABeanDefiningAnnotation() {
        // The lookup of this module: no processor generated a component provider for the test classes
        VaubanContainerBuilder builder = VaubanContainer.builder().lookup(MethodHandles.lookup());
        ContainerCustomizer customizer = new VaubanContainerCustomizer(builder);

        assertSame(customizer, customizer.addSyntheticArchiveClass(Plain.class));
        try (VaubanContainer container = builder.build()) {
            assertEquals("plain", container.select(Plain.class).id());
        }
    }

    @Test
    void theBuilderIsReachedByAskingForIt() {
        VaubanContainerBuilder builder = VaubanContainer.builder();
        ContainerCustomizer customizer = new VaubanContainerCustomizer(builder);

        assertSame(builder, customizer.engine(VaubanContainerBuilder.class).orElseThrow());
        assertEquals(Optional.empty(), customizer.engine(String.class));
    }

    @Test
    void theContextAnswersTheStartedContainerAndItsBeanManager() {
        try (VaubanContainer container = VaubanContainer.builder().build()) {
            ExtensionContext context = new ExtensionContextImpl(container, null, null, Optional::empty);

            assertSame(container, context.engine(VaubanContainer.class).orElseThrow());
            assertSame(container.getBeanManager(), context.beanManager());
            assertEquals(Optional.empty(), context.engine(String.class));
        }
    }

    @Test
    void aContextWithoutAContainerAnswersNoEngine() {
        ExtensionContext context = new ExtensionContextImpl(null, null, null, Optional::empty);

        assertTrue(context.engine(VaubanContainer.class).isEmpty());
    }

    /** A holder an extension fills before the start, a bean of the runtime as the pool's and Telemetry's are. */
    @Singleton
    public static class Holder {
        // A managed bean: the container may create it through its constructor, which a host bean's factory replaces
    }

    /** A class with neither a scope nor an {@code @Inject} constructor. */
    public static class Plain {

        public String id() {
            return "plain";
        }
    }
}

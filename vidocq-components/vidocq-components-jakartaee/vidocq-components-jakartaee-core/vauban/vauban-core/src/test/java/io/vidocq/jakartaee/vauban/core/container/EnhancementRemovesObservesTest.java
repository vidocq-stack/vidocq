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
package io.vidocq.jakartaee.vauban.core.container;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("A method whose @Observes an @Enhancement removes is no observer method")
class EnhancementRemovesObservesTest {

    private static final List<String> CALLS = new ArrayList<>();

    public record Order(String id) {
    }

    public record Refund(String id) {
    }

    @ApplicationScoped
    public static class Clerk {
        public void onOrder(@Observes Order order) {
            CALLS.add("clerk:" + order.id());
        }
    }

    public static class Desk {
        public void onOrder(@Observes Order order) {
            CALLS.add("desk:" + order.id());
        }
    }

    @ApplicationScoped
    public static class FrontDesk extends Desk {
    }

    /** The observed parameter is not the first one. */
    @ApplicationScoped
    public static class Assistant {
        public void onOrder(Clerk clerk, @Observes Order order) {
            Objects.requireNonNull(clerk);
            CALLS.add("assistant:" + order.id());
        }
    }

    @ApplicationScoped
    public static class Cashier {
        public void on(@Observes Order order) {
            CALLS.add("order:" + order.id());
        }

        public void on(@Observes Refund refund) {
            CALLS.add("refund:" + refund.id());
        }
    }

    /** Removes {@code @Observes} alone, by a predicate, from the parameters of type {@code Order}. */
    public static class Silencing implements BuildCompatibleExtension {
        @Enhancement(types = {Clerk.class, FrontDesk.class, Assistant.class, Cashier.class})
        public void silence(ClassConfig config) {
            config.methods().stream().flatMap(method -> method.parameters().stream())
                    .filter(parameter -> parameter.info().type().isClass()
                            && parameter.info().type().asClass().declaration().name().equals(Order.class.getName()))
                    .forEach(parameter -> parameter.removeAnnotation(
                            annotation -> annotation.name().equals(Observes.class.getName())));
        }
    }

    @BeforeEach
    void forget() {
        CALLS.clear();
    }

    private static List<String> callsWith(Class<?>... classes) {
        VaubanContainerBuilder builder = VaubanContainer.builder();
        List.of(classes).forEach(builder::addBeanClass);
        try (VaubanContainer container = builder.build()) {
            container.getBeanManager().getEvent().select(Order.class).fire(new Order("1"));
            container.getBeanManager().getEvent().select(Refund.class).fire(new Refund("2"));
        }
        return CALLS;
    }

    @Test
    @DisplayName("the control: without the extension the method observes")
    void observesWithoutTheExtension() {
        assertEquals(List.of("clerk:1"), callsWith(Clerk.class));
    }

    @Test
    @DisplayName("a declared method is not notified")
    void aDeclaredMethodIsNotNotified() {
        assertEquals(List.of(), callsWith(Clerk.class, Silencing.class));
    }

    @Test
    @DisplayName("an inherited method is not notified")
    void anInheritedMethodIsNotNotified() {
        assertEquals(List.of(), callsWith(FrontDesk.class, Silencing.class));
    }

    @Test
    @DisplayName("nor when the observed parameter is not the first")
    void aLaterObservedParameterCounts() {
        assertEquals(List.of(), callsWith(Clerk.class, Assistant.class, Silencing.class));
    }

    @Test
    @DisplayName("an overload that keeps @Observes is still notified")
    void anOverloadThatKeepsItIsNotified() {
        assertEquals(List.of("refund:2"), callsWith(Cashier.class, Silencing.class));
    }
}

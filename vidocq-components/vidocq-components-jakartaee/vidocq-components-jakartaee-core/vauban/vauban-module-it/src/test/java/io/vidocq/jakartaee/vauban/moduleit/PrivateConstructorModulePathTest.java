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
package io.vidocq.jakartaee.vauban.moduleit;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.moduleit.privatector.alone.AloneBean;
import io.vidocq.jakartaee.vauban.moduleit.privatector.injected.InjectedBean;
import io.vidocq.jakartaee.vauban.moduleit.privatector.nested.NestedHolder;
import io.vidocq.jakartaee.vauban.moduleit.privatector.record.PrivateRecordHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A managed bean may have a private constructor, and the container builds it without an {@code opens}, whichever other
 * beans share its package (vauban#694). The generated provider of the package grants the lookup that reaches the
 * private constructor, so every package that holds a managed bean needs one, a package whose beans have nothing for the
 * provider to write in source included. Each package below holds nothing but private-constructor beans, and is
 * neither exported nor opened; the module path enforces it.
 */
@DisplayName("A bean with a private constructor, alone in its package — module path, no opens")
class PrivateConstructorModulePathTest {

    private static void assertNotOpenedToTheContainer(Class<?> type) {
        assertFalse(type.getModule().isOpen(type.getPackageName(), VaubanContainer.class.getModule()),
                type.getPackageName() + " must not be open to the container");
    }

    @Test
    @DisplayName("a private no-arg constructor")
    void aPrivateNoArgConstructor() {
        assertNotOpenedToTheContainer(AloneBean.class);
        try (var container = VaubanContainer.builder().addBeanClass(AloneBean.class).build()) {
            assertEquals("private constructor", container.select(AloneBean.class).origin());
        }
    }

    @Test
    @DisplayName("a private @Inject constructor, its argument resolved")
    void aPrivateInjectConstructor() {
        assertNotOpenedToTheContainer(InjectedBean.class);
        try (var container = VaubanContainer.builder().addBeanClass(InjectedBean.class)
                .addBeanClass(Collaborator.class).build()) {
            assertEquals("hello", container.select(InjectedBean.class).greeting());
        }
    }

    @Test
    @DisplayName("private nested classes, with the implicit and with an explicit private constructor")
    void privateNestedClasses() {
        assertNotOpenedToTheContainer(NestedHolder.class);
        try (var container = VaubanContainer.builder().addBeanClass(NestedHolder.implicitType())
                .addBeanClass(NestedHolder.explicitType()).build()) {
            assertEquals("implicit constructor", String.valueOf(container.select(NestedHolder.implicitType())));
            assertEquals("explicit constructor", String.valueOf(container.select(NestedHolder.explicitType())));
        }
    }

    @Test
    @DisplayName("a private nested record, its canonical constructor annotated @Inject")
    void aPrivateNestedRecord() {
        assertNotOpenedToTheContainer(PrivateRecordHolder.class);
        try (var container = VaubanContainer.builder().addBeanClass(PrivateRecordHolder.type())
                .addBeanClass(Collaborator.class).build()) {
            assertNotNull(container.select(PrivateRecordHolder.type()));
        }
    }
}

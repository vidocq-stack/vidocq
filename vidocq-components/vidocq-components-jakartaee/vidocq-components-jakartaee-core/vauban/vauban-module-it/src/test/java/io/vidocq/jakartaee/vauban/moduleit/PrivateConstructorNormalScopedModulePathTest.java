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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A normal-scoped bean with private constructors only works on the module path, which the build wove (#694): the
 * javac plugin of the processor adds the {@code (ProxyLink)} constructor, the generated client proxy chains to it,
 * and the container's check of the bean class honours it, as the build's validator does. The module opens nothing.
 * The same bean unwoven stays unproxyable (CDI 4.1 section 3.10); {@code PrivateConstructorNormalScopedTest} of
 * {@code vauban-core} and the CDI Lite TCK pin that.
 */
@DisplayName("A normal-scoped bean with private constructors only — module path")
class PrivateConstructorNormalScopedModulePathTest {

    @Test
    @DisplayName("the build wove the (ProxyLink) constructor into the bean")
    void theBuildWovenTheEntryConstructor() {
        var woven = java.util.Arrays.stream(PrivateConstructorService.class.getDeclaredConstructors())
                .anyMatch(c -> c.getParameterCount() == 1
                        && c.getParameterTypes()[0].getName().equals("io.vidocq.jakartaee.vauban.api.ProxyLink"));
        assertTrue(woven, "the javac plugin of the processor did not weave the bean: the test below proves nothing");
    }

    @Test
    @DisplayName("a private no-arg constructor: the bean is looked up through its client proxy")
    void privateNoArgConstructor() {
        try (var container = VaubanContainer.builder().addBeanClass(PrivateConstructorService.class).build()) {
            assertEquals("private constructor", container.select(PrivateConstructorService.class).origin());
        }
    }

    @Test
    @DisplayName("a private @Inject constructor: the bean is looked up through its client proxy")
    void privateInjectConstructor() {
        try (var container = VaubanContainer.builder().addBeanClass(PrivateInjectConstructorService.class)
                .addBeanClass(Collaborator.class).build()) {
            assertEquals("hello through a private constructor",
                    container.select(PrivateInjectConstructorService.class).greet());
        }
    }
}

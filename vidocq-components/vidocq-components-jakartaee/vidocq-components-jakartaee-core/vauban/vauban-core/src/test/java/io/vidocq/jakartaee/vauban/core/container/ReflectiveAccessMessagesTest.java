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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the container says when it reaches a class by reflection: the generated provider of the class's package grants
 * the access, with no {@code opens}; the package is opened otherwise (vauban#694). Both texts used to say that a provider
 * makes the instantiation free of reflection, which is not so for a bean with a private constructor.
 */
@DisplayName("Reflective access: what the container says")
class ReflectiveAccessMessagesTest {

    @Test
    @DisplayName("the access error names the provider of the package, then the opens")
    void accessError() {
        var message = VaubanLookup.cannotAccessMessage("app.beans.Greeter", "app.beans");

        assertTrue(message.startsWith("Cannot reflectively access app.beans.Greeter on the module path"), message);
        assertTrue(message.contains("a generated provider in the package grants the access"), message);
        assertTrue(message.contains("io.vidocq.jakartaee.vauban.api.VaubanComponentProvider"), message);
        assertTrue(message.contains("otherwise open the package: `opens app.beans to io.vidocq.jakartaee.vauban.core;`"), message);
        assertFalse(message.contains("without reflection"), message);
    }

    @Test
    @DisplayName("the trace says a provider in the package grants the access, or the package is opened")
    void fallbackTrace() {
        var message = VaubanContainerBuilder.reflectiveFallbackMessage("app.beans.Greeter");

        assertTrue(message.contains("app.beans.Greeter"), message);
        assertTrue(message.contains("a generated provider in the package grants the access"), message);
        assertTrue(message.contains("otherwise open the package"), message);
        assertFalse(message.contains("requires an open/automatic module"), message);
    }
}

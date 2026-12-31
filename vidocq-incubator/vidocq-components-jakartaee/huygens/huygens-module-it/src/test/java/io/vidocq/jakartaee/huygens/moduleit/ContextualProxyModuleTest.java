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
package io.vidocq.jakartaee.huygens.moduleit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ContextService;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;

/**
 * The application module on the module path: the contextual proxy of an interface
 * of a package the module does not export comes from the generated class, not from
 * the reflective fallback.
 */
class ContextualProxyModuleTest {

    @Test
    void nonExportedInterfaceUsesTheGeneratedClass() {
        ContextService context = Huygens.contextService(ContextServiceSettings.defaults());
        GreetingService service = new GreetingService();

        Object proxy = service.contextualProxy(context);

        assertFalse(Proxy.isProxyClass(proxy.getClass()),
                "the generated class, not the java.lang.reflect.Proxy fallback");
        assertEquals("Hello, World", service.greet(proxy, "World"));
    }
}

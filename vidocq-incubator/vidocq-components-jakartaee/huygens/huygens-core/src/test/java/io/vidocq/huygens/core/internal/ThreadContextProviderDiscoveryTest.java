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
package io.vidocq.huygens.core.internal;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * H2 (PLAN.md): {@code ThreadContextProvider} implementations are discoverable through
 * the {@link java.util.ServiceLoader} mechanism ({@code META-INF/services/jakarta.enterprise.concurrent.spi.ThreadContextProvider}),
 * as the spec javadoc requires.
 *
 * <p>Same pattern as peano's {@code ClassPathServicesTest}: an application on the class
 * path reads {@code META-INF/services}, never the {@code provides} of a
 * {@code module-info.java}. In this surefire run the tests are patched into the named
 * module, where service configuration files are ignored by {@code ServiceLoader} — so
 * this test asserts the class-path contract (the resource lists the provider), and the
 * named-module discovery (through the {@code provides} directive of the adapter module,
 * e.g. {@code huygens-cdi-vauban}) is exercised by the module-path integration tests.
 */
class ThreadContextProviderDiscoveryTest {

    private static final String SERVICE_FILE =
            "META-INF/services/jakarta.enterprise.concurrent.spi.ThreadContextProvider";

    @Test
    void theProviderIsListedForTheClassPath() throws IOException {
        var providers = new ArrayList<String>();
        var resources = getClass().getClassLoader().getResources(SERVICE_FILE);
        while (resources.hasMoreElements()) {
            try (var in = resources.nextElement().openStream()) {
                providers.addAll(List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")));
            }
        }
        assertTrue(providers.contains(RecordingThreadContextProvider.class.getName()), providers::toString);
    }

    @Test
    void discoverDoesNotFailWhenNoProviderIsVisibleInTheModuleLayer() {
        // In this patched-module test runtime, no provider is visible to the ServiceLoader
        // and discovery must still return a usable, empty capture rather than fail.
        var capture = ContextCapture.discover();
        assertNotNull(capture.providerTypes());
    }
}

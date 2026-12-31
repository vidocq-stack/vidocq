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
package io.vidocq.runtime.spi;

import io.vidocq.runtime.spi.config.VidocqConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An extension reads the configuration through {@link VidocqConfig} alone: the text-only view
 * {@code VidocqConfiguration}, deprecated earlier on the 1.0.0 line, is gone before the 1.x promise starts
 * (Vidocq/vidocq#925).
 */
class OneConfigurationViewTest {

    @Test
    void theTextOnlyConfigurationTypeIsGone() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("io.vidocq.runtime.spi.VidocqConfiguration"));
    }

    @Test
    void anExtensionHasOneConfigureMethodAndItTakesTheTypedConfiguration() {
        List<Class<?>> parameters = Arrays.stream(VidocqExtension.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("configure"))
                .map(Method::getParameterTypes)
                .map(types -> types[0])
                .toList();

        assertEquals(List.of(VidocqConfig.class), parameters);
    }

    @Test
    void aContextGivesTheConfigurationThroughConfigAlone() {
        List<String> names = Arrays.stream(ExtensionContext.class.getDeclaredMethods())
                .map(Method::getName)
                .filter(name -> name.equals("configuration") || name.equals("config"))
                .toList();

        assertEquals(List.of("config"), names);
    }
}

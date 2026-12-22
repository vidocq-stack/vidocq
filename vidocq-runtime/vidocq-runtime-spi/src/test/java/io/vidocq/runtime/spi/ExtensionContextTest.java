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
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExtensionContextTest {

    @Test
    void aContextWithoutAReloadLoopHandsNothingOver() {
        assertEquals(Optional.empty(), minimal().devHandover());
    }

    /** A context that does not know the container, a test double for one, answers no engine (Vidocq/vidocq#1175). */
    @Test
    void aContextWithoutAContainerAnswersNoEngine() {
        assertEquals(Optional.empty(), minimal().engine(Object.class));
    }

    private static ExtensionContext minimal() {
        return new ExtensionContext() {
            @Override
            public BeanManager beanManager() {
                return null;
            }

            @Override
            public VidocqConfiguration configuration() {
                return key -> Optional.empty();
            }

            @Override
            public VidocqConfig config() {
                return null;
            }
        };
    }
}

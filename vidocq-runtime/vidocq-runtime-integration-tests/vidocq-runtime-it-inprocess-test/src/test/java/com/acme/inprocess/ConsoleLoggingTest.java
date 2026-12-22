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
package com.acme.inprocess;

import io.vidocq.runtime.junit.VidocqTest;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.logging.Handler;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application {@code @VidocqTest} starts logs through Vidocq's console handler, as a plain start does: the
 * handler that captures the application's log must not make the start keep the JDK default (BUG-20261222-01).
 */
@VidocqTest
class ConsoleLoggingTest {

    private static final String VIDOCQ_CONSOLE_HANDLER = "io.vidocq.runtime.core.console.ConsoleLogHandler";

    @Test
    void theStartInstallsVidocqConsoleHandler() {
        Handler[] handlers = Logger.getLogger("").getHandlers();
        assertTrue(Arrays.stream(handlers).anyMatch(h -> h.getClass().getName().equals(VIDOCQ_CONSOLE_HANDLER)),
                () -> "root handlers: " + Arrays.toString(handlers));
    }
}

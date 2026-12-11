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
import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The test instance is a bean: its @PreDestroy runs when its test is over, as any bean's does. */
@VidocqTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InstanceDestroyedTest {

    private static final String KEY = "acme.instance.destroyed";

    @PreDestroy
    void destroyed() {
        System.setProperty(KEY, System.getProperty(KEY, "") + "x");
    }

    @Test
    @Order(1)
    void theFirstTest() {
        System.clearProperty(KEY);
    }

    @Test
    @Order(2)
    void theInstanceOfTheFirstTestWasDestroyed() {
        assertEquals("x", System.getProperty(KEY));
    }
}

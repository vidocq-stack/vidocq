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
package io.vidocq.jakartaee.vauban.resources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The {@code vidocq.resources.unbound} policy: parsing, precedence, default. */
class ResourceUnboundTest {

    @AfterEach
    void reset() {
        ResourceUnbound.reset();
        System.clearProperty(ResourceUnbound.PROPERTY);
    }

    @Test
    void failIsTheDefault() {
        assertEquals(ResourceUnbound.Policy.FAIL, ResourceUnbound.policy());
    }

    @Test
    void publishSetsThePolicy() {
        ResourceUnbound.publish("null");
        assertEquals(ResourceUnbound.Policy.NULL, ResourceUnbound.policy());
        ResourceUnbound.publish("fail");
        assertEquals(ResourceUnbound.Policy.FAIL, ResourceUnbound.policy());
    }

    @Test
    void resetBackToTheDefault() {
        ResourceUnbound.publish("null");
        ResourceUnbound.reset();
        assertEquals(ResourceUnbound.Policy.FAIL, ResourceUnbound.policy());
    }

    @Test
    void theSystemPropertyWinsOverThePublishedValue() {
        ResourceUnbound.publish("fail");
        System.setProperty(ResourceUnbound.PROPERTY, "null");
        assertEquals(ResourceUnbound.Policy.NULL, ResourceUnbound.policy());
    }

    @Test
    void theSystemPropertyAloneSetsThePolicy() {
        System.setProperty(ResourceUnbound.PROPERTY, " null ");
        assertEquals(ResourceUnbound.Policy.NULL, ResourceUnbound.policy());
    }

    @Test
    void anUnknownValueIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> ResourceUnbound.publish("maybe"));
        System.setProperty(ResourceUnbound.PROPERTY, "maybe");
        assertThrows(IllegalArgumentException.class, ResourceUnbound::policy);
    }
}

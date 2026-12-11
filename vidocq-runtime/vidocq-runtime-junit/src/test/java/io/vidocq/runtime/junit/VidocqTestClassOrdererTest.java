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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The classes of one configuration run together, so that each application starts once; plain classes first. */
class VidocqTestClassOrdererTest {

    @Test
    void classesAreGroupedByConfigurationPlainOnesFirst() {
        List<Class<?>> classes = new ArrayList<>(List.of(ConfiguredFixture.class, DefaultConfigurationFixture.class,
                PlainFixture.class, SameConfigurationOtherOrderFixture.class, SubclassFixture.class));

        List<Class<?>> ordered = VidocqTestClassOrderer.order(classes, Class::getName,
                getClass().getClassLoader());

        assertEquals(List.of(PlainFixture.class, ConfiguredFixture.class, SameConfigurationOtherOrderFixture.class,
                SubclassFixture.class, DefaultConfigurationFixture.class), ordered);
    }
}

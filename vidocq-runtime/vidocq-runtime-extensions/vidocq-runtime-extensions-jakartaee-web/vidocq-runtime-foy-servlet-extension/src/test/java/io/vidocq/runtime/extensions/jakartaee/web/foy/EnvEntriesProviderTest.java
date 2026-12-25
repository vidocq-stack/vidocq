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
package io.vidocq.runtime.extensions.jakartaee.web.foy;

import io.vidocq.foy.internal.webxml.WebAppDescriptor.EnvEntryDef;
import io.vidocq.vauban.naming.JndiName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EnvEntriesProviderTest {

    @Test
    void answersANameUnderJavaCompEnv() throws Exception {
        Object container = new Object();
        EnvEntries.register(container, List.of(new EnvEntryDef("StringValue", "java.lang.String", "something")));
        var provider = new EnvEntriesProvider(container);
        assertEquals(Optional.of("something"), provider.lookup(JndiName.parse("java:comp/env/StringValue")));
    }

    @Test
    void answersATypedValue() throws Exception {
        Object container = new Object();
        EnvEntries.register(container, List.of(new EnvEntryDef("port", "java.lang.Integer", "8080")));
        var provider = new EnvEntriesProvider(container);
        assertEquals(Optional.of(Integer.valueOf(8080)), provider.lookup(JndiName.parse("java:comp/env/port")));
    }

    @Test
    void ignoresNamesOutsideJavaCompEnv() throws Exception {
        Object container = new Object();
        EnvEntries.register(container, List.of(new EnvEntryDef("StringValue", "java.lang.String", "something")));
        var provider = new EnvEntriesProvider(container);
        assertEquals(Optional.empty(), provider.lookup(JndiName.parse("java:comp/StringValue")));
        assertEquals(Optional.empty(), provider.lookup(JndiName.parse("java:global/env/StringValue")));
        assertEquals(Optional.empty(), provider.lookup(JndiName.parse("java:comp/env")));
    }

    @Test
    void answersEmptyForAnUnknownName() throws Exception {
        var provider = new EnvEntriesProvider(new Object());
        assertEquals(Optional.empty(), provider.lookup(JndiName.parse("java:comp/env/Missing")));
    }
}

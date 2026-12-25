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

import io.vidocq.foy.internal.container.VidocqServletContext;
import io.vidocq.foy.internal.webxml.WebAppDescriptor.EnvEntryDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EnvEntriesDeploymentListenerTest {

    @Test
    void registersTheContextsEnvEntries() {
        var context = new VidocqServletContext("/");
        context.setEnvEntries(List.of(new EnvEntryDef("StringValue", "java.lang.String", "something")));
        Object container = new Object();
        EnvEntriesDeploymentListener.register(context, container);
        assertEquals(Optional.of("something"), EnvEntries.lookup(container, "StringValue"));
    }

    @Test
    void registersNothingWithoutEntries() {
        var context = new VidocqServletContext("/");
        Object container = new Object();
        EnvEntriesDeploymentListener.register(context, container);
        assertEquals(Optional.empty(), EnvEntries.lookup(container, "StringValue"));
    }

    @Test
    void deployedDoesNothingWithoutAContainer() {
        var context = new VidocqServletContext("/");
        context.setEnvEntries(List.of(new EnvEntryDef("StringValue", "java.lang.String", "something")));
        assertDoesNotThrow(() -> new EnvEntriesDeploymentListener().deployed(context, null));
    }
}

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

package io.vidocq.jakartaee.bodoni.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.servlet.jsp.PageContext;

import org.junit.jupiter.api.Test;

class ScopesTest {

    @Test
    void namesMapToPageContextConstants() {
        assertEquals(PageContext.PAGE_SCOPE, Scopes.of(null));
        assertEquals(PageContext.PAGE_SCOPE, Scopes.of("page"));
        assertEquals(PageContext.REQUEST_SCOPE, Scopes.of("request"));
        assertEquals(PageContext.SESSION_SCOPE, Scopes.of("session"));
        assertEquals(PageContext.APPLICATION_SCOPE, Scopes.of("application"));
    }

    @Test
    void unknownScopeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> Scopes.of("global"));
        assertThrows(IllegalArgumentException.class, () -> Scopes.of("Page"));
        assertThrows(IllegalArgumentException.class, () -> Scopes.of(""));
    }
}

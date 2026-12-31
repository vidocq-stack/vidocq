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
package io.vidocq.jakartaee.foy.internal.security;

import com.code_intelligence.jazzer.junit.FuzzTest;

/** The {@code Authorization} header of BASIC, read before the caller is known: a result or none, never a failure. */
class BasicAuthorizationFuzzTest {

    @FuzzTest
    void parse(byte[] input) {
        var text = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);
        BasicAuthenticator.parse(text);
        BasicAuthenticator.parse("Basic " + text);
        BasicAuthenticator.parse("Basic " + java.util.Base64.getEncoder().encodeToString(input));
    }
}

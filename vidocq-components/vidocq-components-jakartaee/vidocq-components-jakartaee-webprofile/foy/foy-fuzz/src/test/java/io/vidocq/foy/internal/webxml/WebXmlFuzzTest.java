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
package io.vidocq.foy.internal.webxml;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import com.code_intelligence.jazzer.junit.FuzzTest;

/** A {@code web.xml} or a {@code web-fragment.xml}: it parses or is refused with an {@code IOException}. */
class WebXmlFuzzTest {

    @FuzzTest
    void parse(byte[] input) {
        try {
            WebXmlParser.parse(new ByteArrayInputStream(input));
        } catch (IOException _) {
            // Refused.
        }
        try {
            WebXmlParser.parseFragment(new ByteArrayInputStream(input));
        } catch (IOException _) {
            // Refused.
        }
    }
}

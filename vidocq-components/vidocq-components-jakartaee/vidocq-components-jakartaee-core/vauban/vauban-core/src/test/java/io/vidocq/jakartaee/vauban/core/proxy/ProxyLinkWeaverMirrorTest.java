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
package io.vidocq.jakartaee.vauban.core.proxy;

import io.vidocq.jakartaee.vauban.api.ProxyLink;
import io.vidocq.jakartaee.vauban.weaver.ProxyLinkWeaver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ProxyLinkWeaver} depends on nothing, since it doubles as a self-contained agent jar, so it
 * copies the names it rewires instead of reading them from {@code vauban-api} and
 * {@link ClientProxyShape}. A copy that drifts would leave every client proxy unwoven, and the
 * container would fall back to reflection. These assertions fail first (Vidocq/vidocq#1028).
 */
@DisplayName("ProxyLinkWeaver — its copies of the proxy names match their authority")
class ProxyLinkWeaverMirrorTest {

    @Test
    @DisplayName("the marker type is ProxyLink")
    void theMarkerTypeIsProxyLink() {
        assertEquals(ProxyLink.CLASS_NAME, ProxyLinkWeaver.PROXY_LINK_CLASS);
        assertEquals(ClientProxyShape.PROXY_LINK_CLASS, ProxyLinkWeaver.PROXY_LINK_CLASS);
    }

    @Test
    @DisplayName("the proxy suffix is the generators' suffix")
    void theProxySuffixIsTheGeneratorsSuffix() {
        assertEquals(ClientProxyShape.PROXY_SUFFIX, ProxyLinkWeaver.PROXY_SUFFIX);
    }

    @Test
    @DisplayName("the delegate field is the generators' delegate field")
    void theDelegateFieldIsTheGeneratorsDelegateField() {
        assertEquals(ClientProxyShape.FIELD_DELEGATE, ProxyLinkWeaver.FIELD_DELEGATE);
    }
}

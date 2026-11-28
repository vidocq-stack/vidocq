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
package io.vidocq.runtime.arquillian;

import org.jboss.arquillian.container.spi.ConfigurationException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code https} and {@code configuration} properties of the container (Vidocq/vidocq#872): a container that
 * serves its deployments over the runtime's HTTPS listener, with the runtime configuration of each boot.
 */
class HttpsContainerConfigTest {

    @Test
    void neitherIsSetByDefault() {
        VidocqContainerConfig config = new VidocqContainerConfig();

        assertFalse(config.isHttps());
        assertEquals(Map.of(), config.configurationProperties());
    }

    @Test
    void theConfigurationIsOneKeyPerLineOrSemicolon() throws Exception {
        VidocqContainerConfig config = new VidocqContainerConfig();
        config.setConfiguration("""
                vidocq.tls.key-store = /tmp/server.p12
                # a comment
                vidocq.tls.client-auth=request; vidocq.servlet.users.cts.subject-dn=CN=CTS, OU=Java Software

                """);
        config.validate();

        assertEquals(Map.of(
                "vidocq.tls.key-store", "/tmp/server.p12",
                "vidocq.tls.client-auth", "request",
                "vidocq.servlet.users.cts.subject-dn", "CN=CTS, OU=Java Software"), config.configurationProperties());
    }

    @Test
    void anEntryWithoutAnEqualsSignIsRefused() {
        VidocqContainerConfig config = new VidocqContainerConfig();
        config.setConfiguration("vidocq.tls.key-store");

        ConfigurationException e = assertThrows(ConfigurationException.class, config::validate);
        assertTrue(e.getMessage().contains("vidocq.tls.key-store"), e.getMessage());
    }

    @Test
    void theHttpsSwitchIsKept() {
        VidocqContainerConfig config = new VidocqContainerConfig();
        config.setHttps(true);

        assertTrue(config.isHttps());
    }
}

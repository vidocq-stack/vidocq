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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ServletSectionTest {

    private final FoyDeployments deployments = new FoyDeployments();

    @AfterEach
    void forget() {
        deployments.closeAll(Optional.empty());
    }

    @Test
    void contributesTheServletSection() {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);

        assertEquals("servlet", extension.id());
        assertEquals("Servlet (Foy)", extension.title());
    }

    @Test
    void inactiveWithoutDeployment() {
        RecordingSection section = new RecordingSection();

        new FoyExtension((l, p, h, o) -> {}, deployments).contribute(null, section);

        assertEquals("inactive: no web component", section.summary);
    }

    @Test
    void summarizesTheLiveDeployments(@TempDir Path root) throws Exception {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);
        extension.configure(new MapConfiguration(Map.of("vidocq.servlet.session-timeout", "120")));
        extension.start(null, FoyExtensionTest.config(Map.of()),
                FoyExtensionTest.loaderWith(root, FoyExtensionTest.WEB_XML));
        RecordingSection section = new RecordingSection();

        extension.contribute(null, section);

        assertEquals("1 servlet(s), 0 filter(s) at /", section.summary);
        assertEquals("default", section.rows.get("Listener"));
        assertEquals("2 min", section.rows.get("Session timeout"));
    }

    /** Vidocq/vidocq#877: where a CONFIDENTIAL constraint redirects a plain request. */
    @Test
    void saysWhereAConfidentialConstraintRedirects(@TempDir Path root) throws Exception {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);
        extension.configure(new MapConfiguration(Map.of("vidocq.servlet.confidential-port", " 443 ")));
        extension.start(null, FoyExtensionTest.config(Map.of("vidocq.servlet.confidential-port", "443")),
                FoyExtensionTest.loaderWith(root, FoyExtensionTest.WEB_XML));
        RecordingSection section = new RecordingSection();

        extension.contribute(null, section);

        assertEquals("443 (vidocq.servlet.confidential-port)", section.rows.get("Confidential port"));
    }

    @Test
    void theConfidentialPortIsTheOneTheHttpsListenerBoundUnlessConfigured() {
        assertEquals(Optional.of("43127 (the https listener)"), FoyExtension.confidentialPortRow(null, 43127));
        assertEquals(Optional.of("443 (vidocq.servlet.confidential-port)"),
                FoyExtension.confidentialPortRow("443", 43127));
        assertEquals(Optional.empty(), FoyExtension.confidentialPortRow(null, -1), "no HTTPS listener: 403");
    }

    @Test
    void noConfidentialPortRowWithoutAnHttpsListener(@TempDir Path root) throws Exception {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);
        extension.configure(new MapConfiguration(Map.of()));
        extension.start(null, FoyExtensionTest.config(Map.of()),
                FoyExtensionTest.loaderWith(root, FoyExtensionTest.WEB_XML));
        RecordingSection section = new RecordingSection();

        extension.contribute(null, section);

        assertFalse(section.rows.containsKey("Confidential port"), section.rows.toString());
        assertEquals(-1, FoyDeployments.httpsPort().getAsInt(), "no Chappe server in this test");
    }

    @Test
    void listsTheContextPathServletsAndFilters(@TempDir Path root) throws Exception {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);
        extension.configure(new MapConfiguration(Map.of("vidocq.servlet.context-path", "/shop")));
        extension.start(null, FoyExtensionTest.config(Map.of()), FoyExtensionTest.loaderWith(root, WITH_FILTER));
        RecordingSection section = new RecordingSection();

        extension.contribute(null, section);

        assertEquals("/shop", section.rows.get("Context path"));
        assertEquals(java.util.List.of("hello → /hello"), section.lists.get("Servlets"));
        assertEquals(java.util.List.of("stamp → /*"), section.lists.get("Filters"));
        // Foy lists the container's own (CDI) listeners first, then the application's.
        assertTrue(section.lists.get("Listeners").contains(
                "io.vidocq.runtime.extensions.jakartaee.web.foy.fixture.LifecycleListener"), section.lists.toString());
    }

    /** {@link FoyExtensionTest#WEB_XML} plus a filter on every path. */
    static final String WITH_FILTER = FoyExtensionTest.WEB_XML.replace("</web-app>", """
              <filter>
                <filter-name>stamp</filter-name>
                <filter-class>io.vidocq.runtime.extensions.jakartaee.web.foy.fixture.StampFilter</filter-class>
              </filter>
              <filter-mapping>
                <filter-name>stamp</filter-name>
                <url-pattern>/*</url-pattern>
              </filter-mapping>
            </web-app>
            """);

    @Test
    void sessionsThatNeverExpireSayNever(@TempDir Path root) throws Exception {
        FoyExtension extension = new FoyExtension((l, p, h, o) -> {}, deployments);
        extension.configure(new MapConfiguration(Map.of("vidocq.servlet.session-timeout", "0")));
        extension.start(null, FoyExtensionTest.config(Map.of()),
                FoyExtensionTest.loaderWith(root, FoyExtensionTest.WEB_XML));
        RecordingSection section = new RecordingSection();

        extension.contribute(null, section);

        assertEquals("never", section.rows.get("Session timeout"));
    }
}

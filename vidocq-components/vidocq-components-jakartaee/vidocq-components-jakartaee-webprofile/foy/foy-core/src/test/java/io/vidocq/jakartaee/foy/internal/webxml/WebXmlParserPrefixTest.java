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
package io.vidocq.jakartaee.foy.internal.webxml;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A descriptor whose elements carry a namespace prefix reads as the same descriptor without it (BUG-20261210-14). */
class WebXmlParserPrefixTest {

    private static WebAppDescriptor parse(String xml) throws IOException {
        return WebXmlParser.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static WebAppDescriptor plain(String body) throws IOException {
        return parse("<web-app version=\"6.1\">" + body + "</web-app>");
    }

    @Test
    void aPrefixedSecurityConstraintKeepsItsCollectionAndRoles() throws IOException {
        var d = parse("""
                <j:web-app xmlns:j="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                  <j:security-constraint>
                    <j:web-resource-collection>
                      <j:web-resource-name>admin</j:web-resource-name>
                      <j:url-pattern>/admin/*</j:url-pattern>
                      <j:http-method>GET</j:http-method>
                    </j:web-resource-collection>
                    <j:auth-constraint><j:role-name>admin</j:role-name></j:auth-constraint>
                    <j:user-data-constraint>
                      <j:transport-guarantee>CONFIDENTIAL</j:transport-guarantee>
                    </j:user-data-constraint>
                  </j:security-constraint>
                </j:web-app>
                """);
        var constraint = d.securityConstraints().getFirst();
        assertEquals(1, constraint.collections().size());
        var collection = constraint.collections().getFirst();
        assertEquals("admin", collection.name());
        assertEquals(List.of("/admin/*"), collection.urlPatterns());
        assertEquals(List.of("GET"), collection.httpMethods());
        assertEquals(List.of("admin"), constraint.rolesAllowed());
        assertEquals("CONFIDENTIAL", constraint.transportGuarantee());
    }

    @Test
    void prefixedServletsMappingsAndParametersAreRead() throws IOException {
        var d = parse("""
                <j:web-app xmlns:j="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                  <j:context-param><j:param-name>p</j:param-name><j:param-value>v</j:param-value></j:context-param>
                  <j:servlet><j:servlet-name>s</j:servlet-name><j:servlet-class>a.S</j:servlet-class></j:servlet>
                  <j:servlet-mapping><j:servlet-name>s</j:servlet-name><j:url-pattern>/s</j:url-pattern></j:servlet-mapping>
                </j:web-app>
                """);
        assertEquals(Map.of("p", "v"), d.contextParams());
        assertEquals("a.S", d.servlets().getFirst().className());
        assertEquals(new WebAppDescriptor.ServletMappingDef("s", "/s"), d.servletMappings().getFirst());
    }

    @Test
    void aSecurityConstraintWithoutACollectionFailsTheDescriptor() {
        var e = assertThrows(IOException.class, () -> plain("""
                <security-constraint>
                  <auth-constraint><role-name>admin</role-name></auth-constraint>
                </security-constraint>
                """));
        assertTrue(e.getMessage().contains("<web-resource-collection>"), e.getMessage());
    }

    @Test
    void aCollectionWithoutAUrlPatternFailsTheDescriptor() {
        var e = assertThrows(IOException.class, () -> plain("""
                <security-constraint>
                  <web-resource-collection><web-resource-name>none</web-resource-name></web-resource-collection>
                  <auth-constraint><role-name>admin</role-name></auth-constraint>
                </security-constraint>
                """));
        assertTrue(e.getMessage().contains("<url-pattern>"), e.getMessage());
    }

    /** The DTD of Servlet 2.2 and 2.3 allows a collection without a pattern: it is skipped, not fatal. */
    @Test
    void aServlet23CollectionWithoutAUrlPatternIsSkipped() throws IOException {
        var d = parse("""
                <web-app version="2.3">
                  <security-constraint>
                    <web-resource-collection><web-resource-name>none</web-resource-name></web-resource-collection>
                    <web-resource-collection>
                      <web-resource-name>admin</web-resource-name><url-pattern>/admin/*</url-pattern>
                    </web-resource-collection>
                    <auth-constraint><role-name>admin</role-name></auth-constraint>
                  </security-constraint>
                  <security-constraint>
                    <web-resource-collection><web-resource-name>empty</web-resource-name></web-resource-collection>
                  </security-constraint>
                </web-app>
                """);

        assertEquals(1, d.securityConstraints().size());
        var constraint = d.securityConstraints().getFirst();
        assertEquals(1, constraint.collections().size());
        assertEquals("admin", constraint.collections().getFirst().name());
        assertEquals(List.of("admin"), constraint.rolesAllowed());
    }

    @Test
    void aServlet23ConstraintWithoutACollectionStillFailsTheDescriptor() {
        var e = assertThrows(IOException.class, () -> parse("""
                <web-app version="2.3">
                  <security-constraint><auth-constraint><role-name>admin</role-name></auth-constraint></security-constraint>
                </web-app>
                """));
        assertTrue(e.getMessage().contains("<web-resource-collection>"), e.getMessage());
    }
}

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

import java.io.ByteArrayInputStream;
import java.io.IOException;

import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

/** A {@code web.xml} or a {@code web-fragment.xml}: it parses or is refused with an {@code IOException}. */
class WebXmlFuzzTest {

    @DictionaryEntries({
        "<absolute-ordering>", "</absolute-ordering>", "<after>", "</after>", "<async-supported>",
        "</async-supported>", "<auth-constraint>", "</auth-constraint>", "<auth-method>", "</auth-method>",
        "<before>", "</before>", "<context-param>", "</context-param>", "<cookie-config>", "</cookie-config>",
        "<deny-uncovered-http-methods>", "</deny-uncovered-http-methods>", "<description>", "</description>",
        "<dispatcher>", "</dispatcher>", "<distributable>", "</distributable>", "<enabled>", "</enabled>",
        "<env-entry>", "</env-entry>", "<env-entry-name>", "</env-entry-name>", "<env-entry-value>",
        "</env-entry-value>", "<injection-target>", "</injection-target>", "<resource-ref>", "</resource-ref>",
        "<res-ref-name>", "</res-ref-name>", "<data-source>", "</data-source>", "<post-construct>",
        "</post-construct>", "<lifecycle-callback-method>", "</lifecycle-callback-method>",
        "<error-code>", "</error-code>", "<error-page>", "</error-page>", "<exception-type>",
        "</exception-type>", "<extension>", "</extension>", "<filter>", "</filter>", "<filter-class>",
        "</filter-class>", "<filter-mapping>", "</filter-mapping>", "<filter-name>", "</filter-name>",
        "<form-error-page>", "</form-error-page>", "<form-login-config>", "</form-login-config>",
        "<form-login-page>", "</form-login-page>", "<http-method>", "</http-method>", "<http-method-omission>",
        "</http-method-omission>", "<http-only>", "</http-only>", "<init-param>", "</init-param>",
        "<jsp-config>", "</jsp-config>", "<jsp-file>", "</jsp-file>", "<jsp-property-group>",
        "</jsp-property-group>", "<listener>", "</listener>", "<listener-class>", "</listener-class>",
        "<load-on-startup>", "</load-on-startup>", "<locale>", "</locale>", "<locale-encoding-mapping>",
        "</locale-encoding-mapping>", "<locale-encoding-mapping-list>", "</locale-encoding-mapping-list>",
        "<location>", "</location>", "<login-config>", "</login-config>", "<max-age>", "</max-age>",
        "<max-file-size>", "</max-file-size>", "<max-request-size>", "</max-request-size>", "<mime-mapping>",
        "</mime-mapping>", "<mime-type>", "</mime-type>", "<multipart-config>", "</multipart-config>", "<name>",
        "</name>", "<ordering>", "</ordering>", "<others>", "</others>", "<param-name>", "</param-name>",
        "<param-value>", "</param-value>", "<realm-name>", "</realm-name>", "<request-character-encoding>",
        "</request-character-encoding>", "<response-character-encoding>", "</response-character-encoding>",
        "<role-link>", "</role-link>", "<role-name>", "</role-name>", "<run-as>", "</run-as>", "<secure>",
        "</secure>", "<security-constraint>", "</security-constraint>", "<security-role>", "</security-role>",
        "<security-role-ref>", "</security-role-ref>", "<servlet>", "</servlet>", "<servlet-class>",
        "</servlet-class>", "<servlet-mapping>", "</servlet-mapping>", "<servlet-name>", "</servlet-name>",
        "<session-config>", "</session-config>", "<session-timeout>", "</session-timeout>", "<taglib>",
        "</taglib>", "<taglib-location>", "</taglib-location>", "<taglib-uri>", "</taglib-uri>",
        "<tracking-mode>", "</tracking-mode>", "<transport-guarantee>", "</transport-guarantee>",
        "<url-pattern>", "</url-pattern>", "<user-data-constraint>", "</user-data-constraint>",
        "<web-resource-collection>", "</web-resource-collection>", "<web-resource-name>",
        "</web-resource-name>", "<welcome-file>", "</welcome-file>", "<welcome-file-list>",
        "</welcome-file-list>", "<web-app>", "</web-app>", "<web-fragment>", "</web-fragment>"
    })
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

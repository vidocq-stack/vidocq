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
package io.vidocq.jakartaee.vauban.resources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The name rules of the Jakarta EE platform, as {@link ResourceNames} reads them. */
class ResourceNamesTest {

    @Test
    void lookupWinsOverEverything() {
        assertEquals("java:global/jdbc/orders",
                ResourceNames.injectionName("jdbc/audit", "java:global/jdbc/orders", "java:app/jdbc/x",
                        "com.acme.Foo", "ds"));
    }

    @Test
    void aRelativeNameGoesIntoTheComponentEnvironment() {
        assertEquals("java:comp/env/jdbc/audit",
                ResourceNames.injectionName("jdbc/audit", "", "", "com.acme.Foo", "ds"));
    }

    @Test
    void anAbsoluteNameStaysAsItIs() {
        assertEquals("java:app/env/jdbc/audit",
                ResourceNames.injectionName("java:app/env/jdbc/audit", "", "", "com.acme.Foo", "ds"));
    }

    @Test
    void mappedNameIsReadAsAnAbsoluteName() {
        assertEquals("java:global/jdbc/orders",
                ResourceNames.injectionName("", "", "java:global/jdbc/orders", "com.acme.Foo", "ds"));
    }

    @Test
    void theDefaultNameDerivesFromTheClassAndTheMember() {
        assertEquals("java:comp/env/com.acme.Foo/ds",
                ResourceNames.injectionName("", "", "", "com.acme.Foo", "ds"));
    }

    /** Jakarta EE Platform 11 §5.2.5: "The JavaBeans property name (not the method name) is used". */
    @Test
    void aSetterIsNamedAfterItsProperty() {
        assertEquals("myDatabase", ResourceNames.propertyName("setMyDatabase"));
        assertEquals("x", ResourceNames.propertyName("setX"));
        assertEquals("URL", ResourceNames.propertyName("setURL"));
    }

    @Test
    void aMethodThatIsNoSetterKeepsItsName() {
        assertEquals("set", ResourceNames.propertyName("set"));
        assertEquals("settle", ResourceNames.propertyName("settle"));
        assertEquals("orders", ResourceNames.propertyName("orders"));
    }

    @Test
    void aClassLevelReferenceNamesItsEnvironmentEntry() {
        assertEquals("java:comp/env/jdbc/alias", ResourceNames.referenceName("jdbc/alias", "com.acme.Foo"));
        assertEquals("java:comp/env/com.acme.Foo", ResourceNames.referenceName("", "com.acme.Foo"));
    }

    @Test
    void aClassLevelLinkPrefersLookup() {
        assertEquals("java:global/jdbc/orders", ResourceNames.linkTarget("java:global/jdbc/orders", "java:app/x"));
        assertEquals("java:app/x", ResourceNames.linkTarget("", "java:app/x"));
        assertEquals("", ResourceNames.linkTarget("", ""));
    }
}

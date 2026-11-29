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
package io.vidocq.buildinfo;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The plugin descriptor is written by hand: it names the mojo and every parameter {@link BuildInfoMojo} declares, and
 * no other.
 */
class PluginDescriptorTest {

    @Test
    void theDescriptorNamesTheParametersOfTheMojo() throws Exception {
        Document descriptor;
        try (InputStream in = getClass().getResourceAsStream("/META-INF/maven/plugin.xml")) {
            assertNotNull(in, "META-INF/maven/plugin.xml");
            descriptor = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(in);
        }
        assertEquals(BuildInfoMojo.class.getName(),
                descriptor.getElementsByTagName("implementation").item(0).getTextContent());
        Set<String> described = new TreeSet<>();
        NodeList parameters = descriptor.getElementsByTagName("parameter");
        for (int i = 0; i < parameters.getLength(); i++) {
            described.add(((Element) parameters.item(i)).getElementsByTagName("name").item(0).getTextContent());
        }
        Set<String> declared = new TreeSet<>();
        for (Field field : BuildInfoMojo.class.getDeclaredFields()) {
            boolean collaborator = field.getType() == GitStatus.class || field.getType() == GitCommitTime.class;
            if (!Modifier.isStatic(field.getModifiers()) && !collaborator) {
                declared.add(field.getName());
            }
        }

        assertEquals(declared, described);
    }
}

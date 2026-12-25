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

import org.apache.maven.project.MavenProjectHelper;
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
 * The plugin descriptor is written by hand: it names each mojo and every parameter its class declares, and no other.
 */
class PluginDescriptorTest {

    @Test
    void theDescriptorNamesTheParametersOfTheBuildInfoMojo() throws Exception {
        assertDescribes("build-info", BuildInfoMojo.class);
    }

    @Test
    void theDescriptorNamesTheParametersOfTheApiScopeMojo() throws Exception {
        assertDescribes("api-scope", ApiScopeMojo.class);
    }

    @Test
    void theDescriptorNamesTheParametersAndTheComponentOfTheApiInventoryMojo() throws Exception {
        assertDescribes("api-inventory", ApiInventoryMojo.class);
    }

    private static void assertDescribes(String goal, Class<?> mojo) throws Exception {
        Document descriptor;
        try (InputStream in = PluginDescriptorTest.class.getResourceAsStream("/META-INF/maven/plugin.xml")) {
            assertNotNull(in, "META-INF/maven/plugin.xml");
            descriptor = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(in);
        }
        Element described = null;
        NodeList mojos = descriptor.getElementsByTagName("mojo");
        for (int i = 0; i < mojos.getLength(); i++) {
            Element candidate = (Element) mojos.item(i);
            if (goal.equals(candidate.getElementsByTagName("goal").item(0).getTextContent())) {
                described = candidate;
            }
        }
        assertNotNull(described, "the mojo " + goal);
        assertEquals(mojo.getName(), described.getElementsByTagName("implementation").item(0).getTextContent());
        Set<String> parameters = new TreeSet<>();
        NodeList elements = described.getElementsByTagName("parameter");
        for (int i = 0; i < elements.getLength(); i++) {
            parameters.add(((Element) elements.item(i)).getElementsByTagName("name").item(0).getTextContent());
        }
        // A component Maven injects is a requirement of the descriptor, named by its field, not a parameter.
        Set<String> required = new TreeSet<>();
        NodeList requirements = described.getElementsByTagName("requirement");
        for (int i = 0; i < requirements.getLength(); i++) {
            required.add(((Element) requirements.item(i)).getElementsByTagName("field-name").item(0).getTextContent());
        }
        Set<String> declared = new TreeSet<>();
        Set<String> components = new TreeSet<>();
        for (Field field : mojo.getDeclaredFields()) {
            boolean collaborator = field.getType() == GitStatus.class || field.getType() == GitCommitTime.class;
            if (Modifier.isStatic(field.getModifiers()) || collaborator) {
                continue;
            }
            if (field.getType() == MavenProjectHelper.class) {
                components.add(field.getName());
            } else {
                declared.add(field.getName());
            }
        }

        assertEquals(declared, parameters);
        assertEquals(components, required);
    }
}

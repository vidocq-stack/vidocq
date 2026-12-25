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

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The plugin descriptor is written by hand. That it says what the mojo annotations declare is checked by
 * {@code BuildInfoPluginDescriptorTest} of {@code vidocq-archrules}, which this plugin cannot take in test scope. What
 * is left here: every field of a mojo is one Maven sets, a parameter or a component of its goal, but for the
 * collaborators the tests replace, so that a field added without its annotation does not go missing from both.
 */
class PluginDescriptorTest {

    @Test
    void everyFieldOfAMojoIsAParameterOrAComponentOfItsGoal() throws Exception {
        Document descriptor;
        try (InputStream in = PluginDescriptorTest.class.getResourceAsStream("/META-INF/maven/plugin.xml")) {
            assertNotNull(in, "META-INF/maven/plugin.xml");
            DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            descriptor = factory.newDocumentBuilder().parse(in);
        }
        Map<String, Set<String>> described = new TreeMap<>();
        Map<String, Set<String>> fields = new TreeMap<>();
        NodeList mojos = descriptor.getElementsByTagName("mojo");
        for (int i = 0; i < mojos.getLength(); i++) {
            Element mojo = (Element) mojos.item(i);
            String goal = text(mojo, "goal");
            Set<String> names = new TreeSet<>();
            names.addAll(texts(mojo, "parameter", "name"));
            names.addAll(texts(mojo, "requirement", "field-name"));
            described.put(goal, names);
            Set<String> set = new TreeSet<>();
            for (Field field : Class.forName(text(mojo, "implementation")).getDeclaredFields()) {
                boolean collaborator = field.getType() == GitStatus.class || field.getType() == GitCommitTime.class;
                if (!Modifier.isStatic(field.getModifiers()) && !collaborator) {
                    set.add(field.getName());
                }
            }
            fields.put(goal, set);
        }

        assertEquals(Set.of("api-inventory", "api-scope", "build-info"), described.keySet());
        assertEquals(fields, described);
    }

    private static String text(Element parent, String name) {
        return parent.getElementsByTagName(name).item(0).getTextContent().strip();
    }

    private static Set<String> texts(Element mojo, String element, String name) {
        Set<String> texts = new TreeSet<>();
        NodeList entries = mojo.getElementsByTagName(element);
        for (int i = 0; i < entries.getLength(); i++) {
            texts.add(text((Element) entries.item(i), name));
        }
        return texts;
    }
}

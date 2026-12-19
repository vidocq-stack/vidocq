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
package io.vidocq.runtime.maven.dev;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the debugger parameters of {@code vidocq:dev} in the hand-written {@code META-INF/maven/plugin.xml}.
 *
 * <p>The descriptor is not generated from the annotations and the unit tests call the mojo directly: a typo in
 * the {@code debugHost} entry would leave the field {@code null} — the default host, so nothing would fail — and
 * {@code -Dvidocq.dev.debugHost} would silently not open the agent, or a wrong default would open it to the
 * network.
 */
class PluginDescriptorDevDebugTest {

    private static Element dev;

    @BeforeAll
    static void readDescriptor() throws Exception {
        Path file = Path.of("target", "classes", "META-INF", "maven", "plugin.xml");
        assertTrue(Files.isRegularFile(file),
                "run from the module directory after process-resources: " + file.toAbsolutePath());
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        Element root = factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
        for (Element mojo : children(child(root, "mojos"))) {
            if ("dev".equals(text(mojo, "goal"))) {
                dev = mojo;
            }
        }
        assertNotNull(dev, "no <mojo> with <goal>dev</goal> in " + file);
    }

    @Test
    void theDebugHostIsAStringParameterOfTheMojo() throws Exception {
        Element parameter = parameter("debugHost");

        assertEquals("java.lang.String", text(parameter, "type"));
        assertEquals("false", text(parameter, "required"));
        assertEquals(String.class, VidocqDevMojo.class.getDeclaredField("debugHost").getType());
    }

    @Test
    void theDebugHostReadsItsPropertyAndDefaultsToLoopback() {
        Element entry = child(child(dev, "configuration"), "debugHost");

        assertNotNull(entry, "<configuration> has no debugHost entry");
        assertEquals("${vidocq.dev.debugHost}", entry.getTextContent().strip());
        assertEquals("127.0.0.1", entry.getAttribute("default-value"));
        assertEquals("java.lang.String", entry.getAttribute("implementation"));
    }

    /**
     * BUG-20261219-50: the agent is on unless {@code -Dvidocq.dev.debug=false}, the key its announcement names,
     * turns it off.
     */
    @Test
    void debugIsABooleanReadingItsPropertyAndDefaultsToTrue() throws Exception {
        assertEquals("boolean", text(parameter("debug"), "type"));
        assertEquals(boolean.class, VidocqDevMojo.class.getDeclaredField("debug").getType());
        Element entry = child(child(dev, "configuration"), "debug");
        assertNotNull(entry, "<configuration> has no debug entry");
        assertEquals("${vidocq.dev.debug}", entry.getTextContent().strip());
        assertEquals("true", entry.getAttribute("default-value"));
    }

    /**
     * {@code devServices} has no default, so that {@code vidocq.dev.devServices} in the application's files is read
     * when neither {@code -D} nor the goal's configuration sets it ({@link VidocqDevMojo#devServicesEnabled}).
     */
    @Test
    void keepSessionsIsABooleanReadingItsPropertyAndDefaultsToTrue() throws Exception {
        assertEquals("boolean", text(parameter("keepSessions"), "type"));
        assertEquals(boolean.class, VidocqDevMojo.class.getDeclaredField("keepSessions").getType());
        Element entry = child(child(dev, "configuration"), "keepSessions");
        assertNotNull(entry, "<configuration> has no keepSessions entry");
        assertEquals("${vidocq.dev.keepSessions}", entry.getTextContent().strip());
        assertEquals("true", entry.getAttribute("default-value"));
    }

    /** Vidocq/vidocq#877: off unless asked, or every dev session would open an HTTPS port. */
    @Test
    void httpsSelfSignedIsABooleanReadingItsPropertyAndDefaultsToFalse() throws Exception {
        assertEquals("boolean", text(parameter("httpsSelfSigned"), "type"));
        assertEquals(boolean.class, VidocqDevMojo.class.getDeclaredField("httpsSelfSigned").getType());
        Element entry = child(child(dev, "configuration"), "httpsSelfSigned");
        assertNotNull(entry, "<configuration> has no httpsSelfSigned entry");
        assertEquals("${vidocq.dev.httpsSelfSigned}", entry.getTextContent().strip());
        assertEquals("false", entry.getAttribute("default-value"));
    }

    /** BUG-20261117-09: the switch of the classes the child loads when it installs the application layer. */
    @Test
    void preloadClassesIsABooleanReadingItsPropertyAndDefaultsToTrue() throws Exception {
        assertEquals("boolean", text(parameter("preloadClasses"), "type"));
        assertEquals(boolean.class, VidocqDevMojo.class.getDeclaredField("preloadClasses").getType());
        Element entry = child(child(dev, "configuration"), "preloadClasses");
        assertNotNull(entry, "<configuration> has no preloadClasses entry");
        assertEquals("${vidocq.dev.preloadClasses}", entry.getTextContent().strip());
        assertEquals("true", entry.getAttribute("default-value"));
    }

    @Test
    void devServicesIsAnUnsetBooleanReadingItsProperty() throws Exception {
        assertEquals("java.lang.Boolean", text(parameter("devServices"), "type"));
        assertEquals(Boolean.class, VidocqDevMojo.class.getDeclaredField("devServices").getType());
        Element entry = child(child(dev, "configuration"), "devServices");
        assertNotNull(entry, "<configuration> has no devServices entry");
        assertEquals("${vidocq.dev.devServices}", entry.getTextContent().strip());
        assertEquals("", entry.getAttribute("default-value"), "no default: the application's files must be read");
    }

    /**
     * {@code debugPort} has no default, so that the goal tells a port the user set, which a busy one fails, from the
     * default one, which a busy one moves to a free port (BUG-20261114-03).
     */
    @Test
    void theDebugPortIsAnUnsetIntegerReadingItsProperty() throws Exception {
        assertEquals("java.lang.Integer", text(parameter("debugPort"), "type"));
        assertEquals(Integer.class, VidocqDevMojo.class.getDeclaredField("debugPort").getType());
        Element entry = child(child(dev, "configuration"), "debugPort");
        assertNotNull(entry, "<configuration> has no debugPort entry");
        assertEquals("${vidocq.dev.debugPort}", entry.getTextContent().strip());
        assertEquals("java.lang.Integer", entry.getAttribute("implementation"));
        assertEquals("", entry.getAttribute("default-value"), "no default: a port the user set must be told apart");
    }

    private static Element parameter(String name) {
        for (Element element : children(child(dev, "parameters"))) {
            if (name.equals(text(element, "name"))) {
                return element;
            }
        }
        throw new AssertionError("no parameter " + name);
    }

    private static String text(Element parent, String name) {
        Element child = child(parent, name);
        return child == null ? null : child.getTextContent().strip();
    }

    private static Element child(Element parent, String name) {
        for (Element element : children(parent)) {
            if (element.getTagName().equals(name)) {
                return element;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent) {
        List<Element> elements = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element) {
                elements.add(element);
            }
        }
        return elements;
    }
}

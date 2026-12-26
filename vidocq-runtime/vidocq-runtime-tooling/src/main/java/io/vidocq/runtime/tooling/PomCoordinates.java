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
package io.vidocq.runtime.tooling;

import javax.xml.stream.Location;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The coordinates a pom names, with the line of each (Vidocq/vidocq#1402): its parent, its dependencies, its
 * dependency management and its plugins. A {@code ${property}} is replaced by the value the same pom gives it. What
 * the pom inherits is not read: the analysis reads the files of the project, not the model Maven builds.
 *
 * <p>The reader is hardened against external entities and never throws: a pom it cannot read to the end gives what
 * came before the error, and the error.</p>
 */
final class PomCoordinates {

    private static final String PLUGIN = "plugin";
    private static final String DEFAULT_PLUGIN_GROUP = "org.apache.maven.plugins";
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]+)}");
    private static final int MAX_SUBSTITUTIONS = 5;

    /** One coordinate; {@code role} is {@code parent}, {@code dependency} or {@code plugin}; {@code scope} may be null. */
    record Coordinate(int line, String role, String groupId, String artifactId, String scope) {}

    /** The coordinates read, and why the rest could not be: {@code problem} is null when the pom was read whole. */
    record Result(List<Coordinate> coordinates, String problem, int problemLine) {}

    /** An element being read: where it starts, what its leaf children say. */
    private static final class Frame {
        final String name;
        final int line;
        final StringBuilder text = new StringBuilder();
        final Map<String, String> leaves = new HashMap<>();
        boolean hasChildren;

        Frame(String name, int line) {
            this.name = name;
            this.line = line;
        }
    }

    /** A reader {@code try} closes, {@link XMLStreamReader} not being {@link AutoCloseable}. */
    private interface ClosingReader extends AutoCloseable {
        @Override
        void close() throws XMLStreamException;
    }

    private PomCoordinates() {}

    /** The coordinates of a pom's text; see the class comment for what is not read. */
    static Result read(String pomXml) {
        List<Coordinate> raw = new ArrayList<>();
        Map<String, String> properties = new LinkedHashMap<>();
        String problem = null;
        int problemLine = 0;
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(pomXml));
            try (var _ = (ClosingReader) reader::close) {
                collect(reader, raw, properties);
            }
        } catch (XMLStreamException e) {
            problem = describe(e);
            Location location = e.getLocation();
            problemLine = location == null ? 0 : Math.max(location.getLineNumber(), 0);
        }
        List<Coordinate> coordinates = raw.stream().map(c -> new Coordinate(c.line(), c.role(),
                substitute(c.groupId(), properties), substitute(c.artifactId(), properties), c.scope())).toList();
        return new Result(coordinates, problem, problemLine);
    }

    private static void collect(XMLStreamReader reader, List<Coordinate> coordinates,
            Map<String, String> properties) throws XMLStreamException {
        Deque<Frame> path = new ArrayDeque<>();
        while (reader.hasNext()) {
            int event = reader.next();
            Frame current = path.peek();
            if (event == XMLStreamConstants.START_ELEMENT) {
                if (current != null) {
                    current.hasChildren = true;
                }
                path.push(new Frame(reader.getLocalName(), reader.getLocation().getLineNumber()));
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                end(path, coordinates, properties);
            } else if (current != null && (event == XMLStreamConstants.CHARACTERS
                    || event == XMLStreamConstants.CDATA)) {
                current.text.append(reader.getText());
            }
        }
    }

    private static void end(Deque<Frame> path, List<Coordinate> coordinates, Map<String, String> properties) {
        Frame frame = path.pop();
        Frame parent = path.peek();
        if (parent == null) {
            return;
        }
        if (!frame.hasChildren) {
            String text = frame.text.toString().strip();
            parent.leaves.put(frame.name, text);
            if (parent.name.equals("properties") && path.size() == 2) {
                properties.put(frame.name, text);
            }
            return;
        }
        String role = roleOf(frame.name, parent.name);
        if (!role.isEmpty()) {
            String artifactId = frame.leaves.get("artifactId");
            String groupId = frame.leaves.getOrDefault("groupId", role.equals(PLUGIN) ? DEFAULT_PLUGIN_GROUP : null);
            if (groupId != null && !groupId.isEmpty() && artifactId != null && !artifactId.isEmpty()) {
                coordinates.add(new Coordinate(frame.line, role, groupId, artifactId, frame.leaves.get("scope")));
            }
        }
    }

    /** What an element is, given the element it is in: {@code parent}, {@code dependency} or {@code plugin}; else empty. */
    private static String roleOf(String element, String container) {
        return switch (element) {
            case "parent" -> container.equals("project") ? "parent" : "";
            case "dependency" -> container.equals("dependencies") ? "dependency" : "";
            case PLUGIN -> container.equals("plugins") ? PLUGIN : "";
            default -> "";
        };
    }

    private static String substitute(String value, Map<String, String> properties) {
        String result = value;
        for (int round = 0; round < MAX_SUBSTITUTIONS && result.contains("${"); round++) {
            Matcher matcher = PROPERTY.matcher(result);
            result = matcher.replaceAll(m -> Matcher.quoteReplacement(properties.getOrDefault(m.group(1), m.group())));
        }
        return result;
    }

    private static String describe(XMLStreamException e) {
        String message = String.valueOf(e.getMessage());
        int marker = message.indexOf("Message: ");
        String reason = marker < 0 ? message : message.substring(marker + "Message: ".length());
        return reason.lines().findFirst().orElse(reason).strip();
    }
}

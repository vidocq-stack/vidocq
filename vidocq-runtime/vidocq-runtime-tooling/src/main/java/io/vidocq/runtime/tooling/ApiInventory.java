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

import io.vidocq.runtime.config.keys.Attribute;
import io.vidocq.runtime.config.keys.Fact;
import io.vidocq.runtime.config.keys.KeyCatalog;
import io.vidocq.runtime.config.keys.KeyDescription;
import io.vidocq.runtime.config.keys.KeyFiles;
import io.vidocq.runtime.config.keys.Problem;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The inventory of what the 1.x compatibility promise freezes besides the Java API (Vidocq/vidocq#288,
 * {@code vidocq-runtime/docs/api-inventory-design.md}): the configuration keys the published jars describe and the
 * goals and parameters of the published Maven plugins, one line per fact.
 *
 * <pre>
 * format=1
 * goal|io.vidocq.runtime:vidocq-runtime-maven-plugin:dev
 * goal|io.vidocq.runtime:vidocq-runtime-maven-plugin:dev|param=debounceMillis|type=long|required=false|property=vidocq.dev.debounceMillis|default=250
 * key|vidocq.devconsole.port|type=int|default=8888
 * </pre>
 *
 * <p>A key line gives the facts of its description that a change can break, in this order: {@code type},
 * {@code values}, {@code default}, {@code required}, {@code when}, {@code ref}, {@code deprecated}; the
 * {@code doc} is left out. A goal has a line of its own, so that a goal without a parameter is in the inventory too,
 * and each parameter a build can configure (not {@code editable=false}) has one: its type, whether it is
 * required, the user property of its configuration ({@code ${name}}) or, when that is not one property, the
 * expression as written, and its {@code default-value}. In a value, a backslash, a {@code |} and a line break are
 * written {@code \\}, {@code \|} and {@code \n}, so that a fact stays one line.
 *
 * <p>The lines come sorted, after {@code format=1}, with no date: two runs on the same inputs give the same bytes.
 * The descriptions are read through {@link KeyFiles} and {@link KeyCatalog}; what is wrong in one of them, or a
 * plugin whose descriptor cannot be read, is a {@linkplain #problems() problem}, never a line left out in silence.
 */
public final class ApiInventory {

    /** The first line of the file, the version of its format. */
    public static final String FORMAT = "format=1";

    /** The plugin descriptor in a plugin jar. */
    static final String DESCRIPTOR = "META-INF/maven/plugin.xml";

    private static final Pattern ONE_PROPERTY = Pattern.compile("\\$\\{([^${}]+)}");
    private static final List<Attribute> FROZEN = List.of(Attribute.TYPE, Attribute.VALUES, Attribute.DEFAULT,
            Attribute.REQUIRED, Attribute.WHEN, Attribute.REF, Attribute.DEPRECATED);

    private final List<String> lines;
    private final List<String> problems;

    private ApiInventory(List<String> lines, List<String> problems) {
        this.lines = List.copyOf(lines);
        this.problems = List.copyOf(problems);
    }

    /**
     * Reads the inventory of jars and plugins.
     *
     * @param keyLocations    the published jars, or the directories of their resources or classes, whose
     *                        {@code META-INF/vidocq/config-user-keys.properties} is read
     * @param pluginLocations the published plugins: a jar, a directory holding {@code META-INF/maven/plugin.xml},
     *                        or that file itself
     * @return the inventory; never throws on what a location holds
     */
    public static ApiInventory of(List<Path> keyLocations, List<Path> pluginLocations) {
        TreeSet<String> facts = new TreeSet<>();
        List<String> problems = new ArrayList<>();
        KeyCatalog catalog = KeyCatalog.of(keyLocations.stream().map(KeyFiles::of).toList());
        for (Problem problem : catalog.problems()) {
            problems.add(problem.origin() + ":" + problem.line() + ": " + problem.message());
        }
        for (KeyDescription key : catalog.keys()) {
            facts.add(keyLine(key));
        }
        for (Path location : pluginLocations) {
            try {
                facts.addAll(goalLines(descriptor(location)));
            } catch (IOException | SAXException | ParserConfigurationException | IllegalArgumentException e) {
                problems.add(location + ": " + e.getMessage());
            }
        }
        List<String> lines = new ArrayList<>(facts.size() + 1);
        lines.add(FORMAT);
        lines.addAll(facts);
        return new ApiInventory(lines, problems);
    }

    /** The lines of the inventory: {@link #FORMAT}, then every fact, sorted. */
    public List<String> lines() {
        return lines;
    }

    /** The text of the file: each line followed by a line feed, whatever the system. */
    public String text() {
        return String.join("\n", lines) + "\n";
    }

    /** What could not be read, each naming its file; the inventory is whole when there is none. */
    public List<String> problems() {
        return problems;
    }

    private static String keyLine(KeyDescription key) {
        StringBuilder line = new StringBuilder("key|").append(escape(key.key().text()));
        for (Attribute attribute : FROZEN) {
            Optional<String> value = attribute == Attribute.VALUES
                    ? Optional.of(key.values()).filter(values -> !values.isEmpty()).map(values -> String.join(",", values))
                    : key.fact(attribute).map(Fact::value);
            value.ifPresent(v -> line.append('|').append(attribute.text()).append('=').append(escape(v)));
        }
        return line.toString();
    }

    private static Document descriptor(Path location)
            throws IOException, SAXException, ParserConfigurationException {
        if (Files.isDirectory(location)) {
            Path file = location.resolve(DESCRIPTOR);
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("no " + DESCRIPTOR);
            }
            return parse(file);
        }
        Path name = location.getFileName();
        if (name != null && name.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            try (ZipFile jar = new ZipFile(location.toFile())) {
                ZipEntry entry = jar.getEntry(DESCRIPTOR);
                if (entry == null) {
                    throw new IllegalArgumentException("no " + DESCRIPTOR);
                }
                try (InputStream in = jar.getInputStream(entry)) {
                    return builder().parse(in);
                }
            }
        }
        return parse(location);
    }

    private static Document parse(Path file) throws IOException, SAXException, ParserConfigurationException {
        try (InputStream in = Files.newInputStream(file)) {
            return builder().parse(in);
        }
    }

    /** A parser that reads no DTD, no external entity and no schema: a descriptor needs none. */
    private static DocumentBuilder builder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        // The default handler prints a fatal error before throwing it: the problem says it once.
        builder.setErrorHandler(null);
        return builder;
    }

    private static List<String> goalLines(Document descriptor) {
        Element plugin = descriptor.getDocumentElement();
        String coordinates = text(plugin, "groupId") + ":" + text(plugin, "artifactId");
        if (coordinates.startsWith(":") || coordinates.endsWith(":")) {
            throw new IllegalArgumentException("the descriptor names no groupId or no artifactId");
        }
        List<String> lines = new ArrayList<>();
        for (Element mojo : children(child(plugin, "mojos"), "mojo")) {
            String goal = "goal|" + escape(coordinates + ":" + text(mojo, "goal"));
            lines.add(goal);
            Element configuration = child(mojo, "configuration");
            for (Element parameter : children(child(mojo, "parameters"), "parameter")) {
                if (!"false".equals(text(parameter, "editable"))) {
                    lines.add(goal + parameterFacts(parameter, configuration));
                }
            }
        }
        return lines;
    }

    private static String parameterFacts(Element parameter, Element configuration) {
        String name = text(parameter, "name");
        StringBuilder line = new StringBuilder("|param=").append(escape(name))
                .append("|type=").append(escape(text(parameter, "type")))
                .append("|required=").append(Boolean.parseBoolean(text(parameter, "required")));
        Element configured = child(configuration, name);
        if (configured != null) {
            String expression = configured.getTextContent().strip();
            Matcher property = ONE_PROPERTY.matcher(expression);
            if (property.matches()) {
                line.append("|property=").append(escape(property.group(1)));
            } else if (!expression.isEmpty()) {
                line.append("|expression=").append(escape(expression));
            }
            if (configured.hasAttribute("default-value")) {
                line.append("|default=").append(escape(configured.getAttribute("default-value")));
            }
        }
        return line.toString();
    }

    private static Element child(Element parent, String name) {
        List<Element> found = children(parent, name);
        return found.isEmpty() ? null : found.getFirst();
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> found = new ArrayList<>();
        if (parent == null) {
            return found;
        }
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) {
                found.add(element);
            }
        }
        return found;
    }

    private static String text(Element parent, String name) {
        Element element = child(parent, name);
        return element == null ? "" : element.getTextContent().strip();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("\r\n", "\\n").replace("\n", "\\n")
                .replace("\r", "\\n");
    }
}

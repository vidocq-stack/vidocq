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
package io.vidocq.runtime.spi.resource;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The file of the resource definitions of one type a deployment declares, at {@link #path(String)}: one file holds
 * one type. Written by hand,
 * one {@code key=value} line per entry with the keys sorted: {@link Properties#store} dates the file, and the same
 * definitions must give the same bytes. Keys and values are escaped as {@link Properties} reads them, in ASCII. Each
 * definition is a series of keys under one index: {@code <i>.type}, {@code <i>.name}, {@code <i>.origin},
 * {@code <i>.setting.<member>}, {@code <i>.property.<key>}, {@code <i>} being 0, 1, ... The file ends with the line
 * {@code end=<number of definitions>}, the only key without a dot: {@link #read} requires it to refuse a truncated
 * file.
 */
public final class ResourceDefinitionFile {

    private static final Pattern TYPE_PATTERN = Pattern.compile("[a-z][a-z0-9-]*");

    private static final String TYPE = "type";
    private static final String NAME = "name";
    private static final String ORIGIN = "origin";
    private static final String SETTING_PREFIX = "setting.";
    private static final String PROPERTY_PREFIX = "property.";
    private static final String END = "end";

    private ResourceDefinitionFile() {
    }

    /** The path of the file of the definitions of the given type, in the application. */
    public static String path(String type) {
        if (!TYPE_PATTERN.matcher(type).matches()) {
            throw new IllegalArgumentException("Not a resource type: " + type);
        }
        return "META-INF/vidocq/resource-definitions/" + type + ".properties";
    }

    public static String write(Collection<ResourceDefinition> definitions) {
        List<ResourceDefinition> distinct = DefinitionMerge.distinct(definitions);
        String type = null;
        for (ResourceDefinition definition : distinct) {
            if (type == null) {
                type = definition.type();
            } else if (!type.equals(definition.type())) {
                throw new IllegalArgumentException("One file holds one type: " + type + " and " + definition.type());
            }
        }
        Map<String, String> lines = new TreeMap<>();
        for (int i = 0; i < distinct.size(); i++) {
            ResourceDefinition definition = distinct.get(i);
            String prefix = i + ".";
            lines.put(escaped(prefix + TYPE), escaped(definition.type()));
            lines.put(escaped(prefix + NAME), escaped(definition.name()));
            lines.put(escaped(prefix + ORIGIN), escaped(definition.origin()));
            definition.settings().forEach((member, value) ->
                    lines.put(escaped(prefix + SETTING_PREFIX + member), escaped(value)));
            definition.properties().forEach((key, value) ->
                    lines.put(escaped(prefix + PROPERTY_PREFIX + key), escaped(value)));
        }
        StringBuilder out = new StringBuilder();
        lines.forEach((key, value) -> out.append(key).append('=').append(value).append('\n'));
        out.append(END).append('=').append(distinct.size()).append('\n');
        return out.toString();
    }

    public static List<ResourceDefinition> read(InputStream in) throws IOException {
        Properties properties = new Properties();
        properties.load(in);
        String end = properties.getProperty(END);
        Map<Integer, Map<String, String>> byIndex = new TreeMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (key.equals(END)) {
                continue;
            }
            addKey(byIndex, properties, key);
        }
        List<ResourceDefinition> definitions = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, String>> entry : byIndex.entrySet()) {
            definitions.add(definitionOf(entry.getKey(), entry.getValue()));
        }
        if (end == null || !end.equals(Integer.toString(definitions.size()))) {
            throw new IllegalArgumentException("Missing or wrong end line");
        }
        return definitions;
    }

    /** Checks one key of the file and puts its member and value into the map of its index. */
    private static void addKey(Map<Integer, Map<String, String>> byIndex, Properties properties, String key) {
        int dot = key.indexOf('.');
        if (dot < 0) {
            throw new IllegalArgumentException("No dot in the key " + key);
        }
        int index;
        try {
            index = Integer.parseInt(key.substring(0, dot));
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException("No index in the key " + key);
        }
        String member = key.substring(dot + 1);
        boolean simple = member.equals(TYPE) || member.equals(NAME) || member.equals(ORIGIN);
        boolean named = (member.startsWith(SETTING_PREFIX) && member.length() > SETTING_PREFIX.length())
                || (member.startsWith(PROPERTY_PREFIX) && member.length() > PROPERTY_PREFIX.length());
        if (!simple && !named) {
            throw new IllegalArgumentException("Unknown member in the key " + key);
        }
        byIndex.computeIfAbsent(index, i -> new HashMap<>()).put(member, properties.getProperty(key));
    }

    /** Builds the definition of one index from the members of its keys. */
    private static ResourceDefinition definitionOf(int index, Map<String, String> fields) {
        Map<String, String> settings = new HashMap<>();
        Map<String, String> propertiesOf = new HashMap<>();
        fields.forEach((member, value) -> {
            if (member.startsWith(SETTING_PREFIX)) {
                settings.put(member.substring(SETTING_PREFIX.length()), value);
            } else if (member.startsWith(PROPERTY_PREFIX)) {
                propertiesOf.put(member.substring(PROPERTY_PREFIX.length()), value);
            }
        });
        return new ResourceDefinition(required(fields, index, TYPE), required(fields, index, NAME),
                required(fields, index, ORIGIN), settings, propertiesOf);
    }

    private static String required(Map<String, String> fields, int index, String member) {
        String value = fields.get(member);
        if (value == null) {
            throw new IllegalArgumentException("Missing " + index + "." + member);
        }
        return value;
    }

    /** As {@code Properties} reads it, in ASCII: every other character than a letter, a digit or {@code . / _ -}. */
    private static String escaped(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 128 && Character.isLetterOrDigit(c)) || "./_-".indexOf(c) >= 0) {
                out.append(c);
            } else {
                out.append("\\u").append(HexFormat.of().toHexDigits(c));
            }
        }
        return out.toString();
    }
}

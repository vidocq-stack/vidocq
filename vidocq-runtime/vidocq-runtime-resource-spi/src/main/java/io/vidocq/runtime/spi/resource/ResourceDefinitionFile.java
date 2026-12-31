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

/**
 * The file of the resource definitions a deployment declares, {@value #PATH}. Written by hand,
 * one {@code key=value} line per entry with the keys sorted: {@link Properties#store} dates the file, and the same
 * definitions must give the same bytes. Keys and values are escaped as {@link Properties} reads them, in ASCII. Each
 * definition is a series of keys under one index: {@code <i>.type}, {@code <i>.name}, {@code <i>.origin},
 * {@code <i>.setting.<member>}, {@code <i>.property.<key>}, {@code <i>} being 0, 1, ... The file ends with the line
 * {@code end=<number of definitions>}, the only key without a dot: {@link #read} requires it to refuse a truncated
 * file.
 */
public final class ResourceDefinitionFile {

    public static final String PATH = "META-INF/vidocq/resource-definitions.properties";

    private ResourceDefinitionFile() {
    }

    public static String write(Collection<ResourceDefinition> definitions) {
        List<ResourceDefinition> distinct = DefinitionMerge.distinct(definitions);
        Map<String, String> lines = new TreeMap<>();
        for (int i = 0; i < distinct.size(); i++) {
            ResourceDefinition definition = distinct.get(i);
            String prefix = i + ".";
            lines.put(escaped(prefix + "type"), escaped(definition.type()));
            lines.put(escaped(prefix + "name"), escaped(definition.name()));
            lines.put(escaped(prefix + "origin"), escaped(definition.origin()));
            definition.settings().forEach((member, value) ->
                    lines.put(escaped(prefix + "setting." + member), escaped(value)));
            definition.properties().forEach((key, value) ->
                    lines.put(escaped(prefix + "property." + key), escaped(value)));
        }
        StringBuilder out = new StringBuilder();
        lines.forEach((key, value) -> out.append(key).append('=').append(value).append('\n'));
        out.append("end=").append(distinct.size()).append('\n');
        return out.toString();
    }

    public static List<ResourceDefinition> read(InputStream in) throws IOException {
        Properties properties = new Properties();
        properties.load(in);
        String end = properties.getProperty("end");
        Map<Integer, Map<String, String>> byIndex = new TreeMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (key.equals("end")) {
                continue;
            }
            int dot = key.indexOf('.');
            if (dot < 0) {
                throw new IllegalArgumentException("No dot in the key " + key);
            }
            int index;
            try {
                index = Integer.parseInt(key.substring(0, dot));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("No index in the key " + key);
            }
            String member = key.substring(dot + 1);
            boolean simple = member.equals("type") || member.equals("name") || member.equals("origin");
            boolean named = (member.startsWith("setting.") && member.length() > "setting.".length())
                    || (member.startsWith("property.") && member.length() > "property.".length());
            if (!simple && !named) {
                throw new IllegalArgumentException("Unknown member in the key " + key);
            }
            byIndex.computeIfAbsent(index, i -> new HashMap<>()).put(member, properties.getProperty(key));
        }
        List<ResourceDefinition> definitions = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, String>> entry : byIndex.entrySet()) {
            int index = entry.getKey();
            Map<String, String> fields = entry.getValue();
            Map<String, String> settings = new HashMap<>();
            Map<String, String> propertiesOf = new HashMap<>();
            fields.forEach((member, value) -> {
                if (member.startsWith("setting.")) {
                    settings.put(member.substring("setting.".length()), value);
                } else if (member.startsWith("property.")) {
                    propertiesOf.put(member.substring("property.".length()), value);
                }
            });
            definitions.add(new ResourceDefinition(required(fields, index, "type"), required(fields, index, "name"),
                    required(fields, index, "origin"), settings, propertiesOf));
        }
        if (end == null || !end.equals(Integer.toString(definitions.size()))) {
            throw new IllegalArgumentException("Missing or wrong end line");
        }
        return definitions;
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

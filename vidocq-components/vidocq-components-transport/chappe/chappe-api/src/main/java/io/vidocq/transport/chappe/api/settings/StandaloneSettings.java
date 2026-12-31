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
package io.vidocq.transport.chappe.api.settings;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * {@link ChappeSettings#load()}: the system properties, the environment, the {@code chappe.properties} of the working
 * directory, then the one of the class path, each a layer asked in turn.
 */
final class StandaloneSettings implements ChappeSettings {

    static final String FILE = "chappe.properties";
    private static final String PREFIX = "chappe.";
    /** U+FEFF, which a UTF-8 file may start with. */
    private static final char BYTE_ORDER_MARK = 0xFEFF;

    /** One source: what it answers for a key, and the keys it can list. */
    private record Layer(UnaryOperator<String> lookup, Set<String> keys) {}

    /** Highest priority first. */
    private final List<Layer> layers;

    private StandaloneSettings(List<Layer> layers) {
        this.layers = layers;
    }

    static StandaloneSettings load(ClassLoader loader) {
        Map<String, String> system = new TreeMap<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            system.put(name, System.getProperty(name));
        }
        return load(system, System::getenv, Path.of(""), loader);
    }

    /**
     * @param system      the system properties
     * @param environment gives an environment variable, {@code null} for none
     * @param workingDir  the directory whose {@code chappe.properties} is read
     * @param loader      finds the resource {@code chappe.properties}; {@code null} for none
     */
    static StandaloneSettings load(
            Map<String, String> system, UnaryOperator<String> environment, Path workingDir, ClassLoader loader) {
        Set<String> systemKeys = new LinkedHashSet<>();
        for (String name : system.keySet()) {
            if (name.startsWith(PREFIX) && name.length() > PREFIX.length()) {
                systemKeys.add(name.substring(PREFIX.length()));
            }
        }
        Map<String, String> file = file(workingDir.resolve(FILE));
        Map<String, String> resource = resource(loader);
        return new StandaloneSettings(List.of(
                new Layer(key -> system.get(PREFIX + key), Set.copyOf(systemKeys)),
                new Layer(key -> variable(environment, key), Set.of()),
                new Layer(file::get, file.keySet()),
                new Layer(resource::get, resource.keySet())));
    }

    @Override
    public Optional<String> value(String key) {
        for (Layer layer : layers) {
            String value = layer.lookup().apply(key);
            if (value != null) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    @Override
    public Set<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        layers.forEach(layer -> keys.addAll(layer.keys()));
        return keys;
    }

    @Override
    public String preferred(String key, String alias) {
        for (Layer layer : layers) {
            if (sets(layer, key)) {
                return key;
            }
            if (sets(layer, alias)) {
                return alias;
            }
        }
        return alias;
    }

    /** Whether a layer sets a key: a blank value does not. */
    private static boolean sets(Layer layer, String key) {
        String value = layer.lookup().apply(key);
        return value != null && !value.isBlank();
    }

    /** The variable of a key, under the three names MicroProfile Config tries. */
    private static String variable(UnaryOperator<String> environment, String key) {
        String exact = PREFIX + key;
        StringBuilder sanitized = new StringBuilder(exact.length());
        for (int i = 0; i < exact.length(); i++) {
            char c = exact.charAt(i);
            sanitized.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        for (String name :
                List.of(exact, sanitized.toString(), sanitized.toString().toUpperCase(Locale.ROOT))) {
            String value = environment.apply(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Map<String, String> file(Path file) {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try (InputStream in = Files.newInputStream(file)) {
            return entries(in);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file.toAbsolutePath(), e);
        }
    }

    private static Map<String, String> resource(ClassLoader loader) {
        if (loader == null) {
            return Map.of();
        }
        try (InputStream in = loader.getResourceAsStream(FILE)) {
            return in == null ? Map.of() : entries(in);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the resource " + FILE, e);
        }
    }

    private static Map<String, String> entries(InputStream in) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(decode(in.readAllBytes())));
        Map<String, String> entries = new TreeMap<>();
        properties.stringPropertyNames().forEach(name -> entries.put(name, properties.getProperty(name)));
        return entries;
    }

    /** UTF-8, the encoding of a project, without its byte order mark; ISO-8859-1 when the bytes are not valid UTF-8. */
    private static String decode(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return !text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK ? text.substring(1) : text;
        } catch (CharacterCodingException _) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }
}

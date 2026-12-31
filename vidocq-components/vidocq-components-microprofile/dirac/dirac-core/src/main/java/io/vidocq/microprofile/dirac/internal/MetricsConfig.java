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
package io.vidocq.microprofile.dirac.internal;

import org.eclipse.microprofile.config.ConfigProvider;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Reads a {@code mp.metrics.*} key. They are MicroProfile Config properties (MicroProfile Metrics 5.1, "Configuration
 * for Histogram and Timers" and "Tags"), so every source of the configuration of the application counts: environment
 * variables, {@code vidocq.properties}, a source the application adds.
 *
 * <p>Dirac also runs without MicroProfile Config: the system properties and
 * {@code META-INF/microprofile-config.properties} are read then, the file decoded as UTF-8, else as ISO-8859-1.</p>
 */
final class MetricsConfig {

    private MetricsConfig() {
    }

    /** The value of {@code key}, or {@code null}. */
    static String value(String key) {
        try {
            return MicroProfileConfig.value(key);
        } catch (LinkageError | IllegalStateException _) {
            // No MicroProfile Config API, or no implementation of it: the API reports that with an
            // IllegalStateException.
            return valueWithoutMicroProfileConfig(key);
        }
    }

    static String valueWithoutMicroProfileConfig(String key) {
        var systemValue = System.getProperty(key);
        if (systemValue != null) {
            return systemValue;
        }

        var classLoader = Thread.currentThread().getContextClassLoader();
        if (classLoader == null) {
            classLoader = MetricsConfig.class.getClassLoader();
        }

        try {
            var resources = classLoader.getResources("META-INF/microprofile-config.properties");
            while (resources.hasMoreElements()) {
                try (var input = resources.nextElement().openStream()) {
                    var properties = new Properties();
                    properties.load(new StringReader(text(input.readAllBytes())));
                    var value = properties.getProperty(key);
                    if (value != null) {
                        return value;
                    }
                }
            }
        } catch (IOException _) {
            // Ignore and use defaults.
        }

        return null;
    }

    /**
     * The text of a properties file, decoded as Ravel and Vidocq decode it: UTF-8, else ISO-8859-1 when the bytes are
     * not valid UTF-8, a UTF-8 byte order mark at the start dropped (BUG-20261209-142). Dirac does not depend on Ravel,
     * so it decodes the file itself.
     */
    private static String text(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException _) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    /** In its own class, so that nothing of the API is loaded when it is absent. */
    private static final class MicroProfileConfig {
        private static String value(String key) {
            return ConfigProvider.getConfig().getOptionalValue(key, String.class).orElse(null);
        }
    }
}

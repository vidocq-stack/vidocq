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
package io.vidocq.jakartaee.champollion.codegen.apt;

import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.config.PropertyNamingStrategy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Generated bindings and what a {@code JsonbConfig} or a {@code JsonbDeserializer} asks at run time: a value the
 * deserializer leaves unread is skipped, the names and the encoding of the configuration are the ones used.
 */
@DisplayName("Generated bindings — unread values, names and encoding of the configuration (BUG-20261204-90 to 93)")
class RestBindingsConfigTest {

    private static final Map<String, String> SOURCES = Map.of(
            "cfg.SignResource", """
                    package cfg;
                    import jakarta.ws.rs.*;
                    @Path("/signs")
                    public class SignResource {
                        @POST public Sign add(Sign sign) { return sign; }
                    }
                    """,
            "cfg.Sign", """
                    package cfg;
                    import jakarta.json.bind.annotation.JsonbTypeDeserializer;
                    public class Sign {
                        public String firstSeenYear;
                        @JsonbTypeDeserializer(UnreadDeserializer.class)
                        public Secret secret;
                        public String after;
                    }
                    """,
            "cfg.Secret", """
                    package cfg;
                    public class Secret { public String value; }
                    """,
            "cfg.UnreadDeserializer", """
                    package cfg;
                    import jakarta.json.bind.serializer.*;
                    import jakarta.json.stream.JsonParser;
                    import java.lang.reflect.Type;
                    public class UnreadDeserializer implements JsonbDeserializer<Secret> {
                        @Override public Secret deserialize(JsonParser p, DeserializationContext ctx, Type t) {
                            Secret s = new Secret();
                            s.value = "hidden";
                            return s;
                        }
                    }
                    """);

    private static GeneratedBindings cfg;

    @BeforeAll
    static void compile(@TempDir Path tmp) throws Exception {
        cfg = GeneratedBindings.compile(tmp, SOURCES);
        assertTrue(cfg.hasBinding("cfg.Sign"), () -> "a binding is generated: " + cfg.notes());
    }

    @AfterAll
    static void close() throws Exception {
        cfg.close();
    }

    /** A {@code Jsonb} that finds the generated binding, as in an application. */
    private static Jsonb jsonb(JsonbConfig config) throws ClassNotFoundException {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(cfg.type("cfg.Sign").getClassLoader());
        try {
            return jakarta.json.bind.JsonbBuilder.create(config);
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"s\"", "null", "{\"firstSeenYear\":\"in\",\"b\":[1,{}]}", "[\"after\",[{}]]"})
    void aValueTheDeserializerLeavesUnreadIsSkipped(String value) throws Exception {
        String json = "{\"firstSeenYear\":\"1822\",\"secret\":" + value + ",\"after\":\"a\"}";
        JsonbBinding<Object> binding = cfg.binding("cfg.Sign");
        Object read;
        try (var parser = jakarta.json.Json.createParser(new java.io.StringReader(json))) {
            read = binding.read(parser, null);
        }
        assertEquals("{\"after\":\"a\",\"firstSeenYear\":\"1822\",\"secret\":{\"value\":\"hidden\"}}",
                cfg.runtime().toJson(read));
    }

    @Test
    void theNamesOfTheConfigurationReplaceTheGeneratedOnes() throws Exception {
        PropertyNamingStrategy upperCase = name -> name.toUpperCase(Locale.ROOT);
        try (Jsonb jsonb = jsonb(new JsonbConfig().withPropertyNamingStrategy(upperCase))) {
            Object read = jsonb.fromJson("{\"FIRSTSEENYEAR\":\"1822\"}", cfg.type("cfg.Sign"));
            assertEquals("{\"FIRSTSEENYEAR\":\"1822\"}", jsonb.toJson(read));
        }
        try (Jsonb jsonb = jsonb(new JsonbConfig().withPropertyNamingStrategy(PropertyNamingStrategy.CASE_INSENSITIVE))) {
            Object read = jsonb.fromJson("{\"FIRSTSEENYEAR\":\"1822\"}", cfg.type("cfg.Sign"));
            assertEquals("{\"firstSeenYear\":\"1822\"}", jsonb.toJson(read));
        }
    }

    @Test
    void aGeneratedBindingWritesInTheEncodingOfTheConfiguration() throws Exception {
        String json = "{\"firstSeenYear\":\"hiéroglyphe\"}";
        try (Jsonb jsonb = jsonb(new JsonbConfig().withEncoding("UTF-16LE"))) {
            byte[] body = json.getBytes(StandardCharsets.UTF_16LE);
            Object read = jsonb.fromJson(new ByteArrayInputStream(body), cfg.type("cfg.Sign"));
            var out = new ByteArrayOutputStream();
            jsonb.toJson(read, out);
            assertEquals(json, out.toString(StandardCharsets.UTF_16LE));
        }
    }
}

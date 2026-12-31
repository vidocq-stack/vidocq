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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JsonbConfig#withEncoding}: streams are written in that encoding, and read in it "if the encoding cannot be
 * detected automatically" (Javadoc; JSON-B 3.0 §3.1, detection of RFC 4627 §3).
 */
@DisplayName("JSON-B — the encoding of the configuration (BUG-20261204-93)")
class JsonbEncodingTest {

    private static final String LATIN = "ISO-8859-1";
    private static final String JSON = "{\"zeta\":\"hiéroglyphe\"}";
    private static final Sign SIGN = new Sign("hiéroglyphe");

    public record Sign(String zeta) {}

    private static Jsonb encoding(String name) {
        return JsonbBuilder.create(new JsonbConfig().withEncoding(name));
    }

    private static byte[] written(Jsonb jsonb, Object value) {
        var out = new ByteArrayOutputStream();
        jsonb.toJson(value, out);
        return out.toByteArray();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16", "UTF-16BE", "UTF-16LE", "UTF-32", LATIN})
    void aStreamIsWrittenAndReadBackInIt(String name) throws Exception {
        try (Jsonb jsonb = encoding(name)) {
            byte[] bytes = written(jsonb, SIGN);
            assertEquals(JSON, new String(bytes, Charset.forName(name)));
            assertEquals(SIGN, jsonb.fromJson(new ByteArrayInputStream(bytes), Sign.class));
        }
    }

    @Test
    void aFormattedStreamIsWrittenInItToo() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withEncoding("UTF-16LE").withFormatting(true))) {
            String text = new String(written(jsonb, SIGN), StandardCharsets.UTF_16LE);
            assertTrue(text.contains("\n") && text.contains("hiéroglyphe"), text);
        }
    }

    @Test
    void aBodyLongerThanTheReadBufferIsReadInIt() throws Exception {
        var longOne = new Sign("é".repeat(20_000));
        try (Jsonb jsonb = encoding(LATIN)) {
            assertEquals(longOne, jsonb.fromJson(new ByteArrayInputStream(written(jsonb, longOne)), Sign.class));
        }
    }

    /** A byte order mark, or the zero bytes of UTF-16 and UTF-32, tell the encoding: the configured one is not used. */
    @ParameterizedTest
    @ValueSource(strings = {"UTF-16", "UTF-16BE", "UTF-16LE", "UTF-32BE", "UTF-32LE"})
    void aDetectedEncodingWinsOverIt(String actual) throws Exception {
        try (Jsonb jsonb = encoding(LATIN)) {
            assertEquals(SIGN, jsonb.fromJson(new ByteArrayInputStream(JSON.getBytes(Charset.forName(actual))), Sign.class));
            byte[] marked = ("﻿" + JSON).getBytes(StandardCharsets.UTF_8);
            assertEquals(SIGN, jsonb.fromJson(new ByteArrayInputStream(marked), Sign.class));
        }
    }

    /** The first character of a JSON text is ASCII: without a zero byte the text is not in UTF-16 or UTF-32. */
    @ParameterizedTest
    @ValueSource(strings = {"UTF-16", "UTF-32"})
    void aTextWithoutZeroBytesIsUtf8UnderAWideEncoding(String configured) throws Exception {
        try (Jsonb jsonb = encoding(configured)) {
            assertEquals(SIGN, jsonb.fromJson(new ByteArrayInputStream(JSON.getBytes(StandardCharsets.UTF_8)), Sign.class));
        }
    }

    @Test
    void shortBodiesAreReadInIt() throws Exception {
        try (Jsonb jsonb = encoding(LATIN)) {
            assertEquals(7, jsonb.fromJson(new ByteArrayInputStream(new byte[] {'7'}), Integer.class));
        }
    }

    @Test
    void anUnknownEncodingIsRefusedWhenTheJsonbIsCreated() {
        var e = assertThrows(JsonbException.class, () -> encoding("no-such-encoding"));
        assertTrue(e.getMessage().contains("no-such-encoding"), e.getMessage());
        assertThrows(JsonbException.class, () -> encoding("not a name"));
        assertThrows(JsonbException.class, () -> encoding("ISO-2022-CN"), "Java reads it, and does not write it");
    }
}

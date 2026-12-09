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
package io.vidocq.runtime.core.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Reads the configuration files of an application ({@code application.properties}, {@code vidocq.properties}, the
 * external file) like a {@link java.util.PropertyResourceBundle} reads its file since Java 9 (JEP 226): UTF-8, the
 * encoding of a project; ISO-8859-1, the encoding of {@link Properties#load(InputStream)}, when the bytes are not
 * valid UTF-8, so that a file written for that rule keeps its meaning. The choice holds for the whole file, where the
 * JDK switches to ISO-8859-1 from the buffer of a few kilobytes that is not valid UTF-8 on. A UTF-8 byte order mark
 * at the start is dropped, where {@code PropertyResourceBundle} keeps it in the first key. <code>&#92;uXXXX</code> escapes work in both
 * encodings (BUG-20261209-140, Vidocq/vidocq#1005).
 *
 * <p>Ravel reads its own files the same way, with its own helper: the core does not depend on Ravel.</p>
 */
final class PropertiesFiles {

    private static final String BYTE_ORDER_MARK = "\uFEFF";

    private PropertiesFiles() {
    }

    /**
     * Adds the entries of a properties file to {@code target}, as {@link Properties#load(java.io.Reader)} does.
     *
     * @param target the properties the entries are added to
     * @param in     the content of the file, read to its end and left open
     * @throws IOException              when {@code in} cannot be read
     * @throws IllegalArgumentException when the file holds a malformed <code>&#92;uXXXX</code> escape
     */
    static void load(Properties target, InputStream in) throws IOException {
        target.load(new StringReader(decode(in.readAllBytes())));
    }

    private static String decode(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return text.startsWith(BYTE_ORDER_MARK) ? text.substring(1) : text;
        } catch (CharacterCodingException _) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }
}

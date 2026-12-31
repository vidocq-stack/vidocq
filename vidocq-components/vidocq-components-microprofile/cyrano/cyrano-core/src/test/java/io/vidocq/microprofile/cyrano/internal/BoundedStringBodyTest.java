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
package io.vidocq.microprofile.cyrano.internal;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.http.HttpHeaders;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The charset of a response body: the {@code charset} parameter of its media type (RFC 9110, 8.3.1). */
class BoundedStringBodyTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', textBlock = """
            text/plain                                                   | UTF-8
            text/plain; charset=ISO-8859-1                               | ISO-8859-1
            text/plain;CHARSET="us-ascii";boundary=a                     | US-ASCII
            text/plain; charset=no-such-charset                          | UTF-8
            text/plain; charset=                                         | UTF-8
            text/plain; x-charset=UTF-16BE                               | UTF-8
            text/plain; x-charset=UTF-16BE; charset=ISO-8859-1           | ISO-8859-1
            text/plain; title="a ; charset=UTF-16BE"; charset=ISO-8859-1 | ISO-8859-1
            text/plain; title="a \\" ; charset=UTF-16BE"                  | UTF-8
            text/plain; title="unterminated ; charset=UTF-16BE           | UTF-8
            """)
    void the_charset_is_that_of_the_charset_parameter(String contentType, String charset) {
        HttpHeaders headers = HttpHeaders.of(Map.of("Content-Type", List.of(contentType)), (_, _) -> true);

        assertEquals(Charset.forName(charset), BoundedStringBody.charsetOf(headers));
    }
}

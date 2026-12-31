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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.Test;

import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request field value that reaches an exception message has its control characters escaped: an HTTP/2 client can
 * send CR and LF in a value, and the message ends up in the server log (BUG-20261212-13).
 */
class HeaderValueInExceptionMessageTest {

    private static final String FORGED = "x\r\n[INFO ] forged record\u0000";

    private record FakeRequest(String name, String value) implements Request {
        @Override public HttpMethod method() { return HttpMethod.POST; }
        @Override public URI uri() { return URI.create("http://localhost/x"); }
        @Override public String path() { return "/x"; }
        @Override public String query() { return null; }
        @Override public Headers headers() {
            return Headers.builder().add("Host", "localhost").add(name, value).build();
        }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
        @Override public HttpVersion version() { return HttpVersion.HTTP_2; }
        @Override public boolean isSecure() { return false; }
        @Override public InetSocketAddress remoteAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);
        }
        @Override public InetSocketAddress localAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080);
        }
    }

    private static HttpServletRequestImpl request(String name, String value) {
        return new HttpServletRequestImpl(new FakeRequest(name, value), new VidocqServletContext("/ctx"), "/ctx",
                "/x", null);
    }

    private static void assertEscaped(String message) {
        assertFalse(message.contains("\r"), message);
        assertFalse(message.contains("\n"), message);
        assertFalse(message.contains("\u0000"), message);
        // Escaped, not dropped: the value stays readable in the message.
        assertTrue(message.contains("x\\u000d\\u000a[INFO ] forged record"), message);
    }

    @Test
    void anUnknownContentTypeCharsetIsEscapedInTheReaderException() {
        var request = request("Content-Type", "text/plain; charset=" + FORGED);
        var e = assertThrows(UnsupportedEncodingException.class, request::getReader);
        assertEscaped(e.getMessage());
    }

    @Test
    void anUnreadableDateHeaderIsEscapedInTheException() {
        var request = request("If-Modified-Since", FORGED);
        var e = assertThrows(IllegalArgumentException.class, () -> request.getDateHeader("If-Modified-Since"));
        assertEscaped(e.getMessage());
    }

    @Test
    void anUnreadableIntHeaderIsEscapedInTheException() {
        var request = request("X-Count", FORGED);
        var e = assertThrows(NumberFormatException.class, () -> request.getIntHeader("X-Count"));
        assertEscaped(e.getMessage());
    }

    @Test
    void aContentTypeThatIsNotMultipartIsEscapedInTheGetPartsException() {
        var request = request("Content-Type", "text/plain; " + FORGED);
        var e = assertThrows(jakarta.servlet.ServletException.class, request::getParts);
        assertEscaped(e.getMessage());
    }

    @Test
    void aPrintableIntHeaderKeepsTheJdkMessage() {
        var request = request("X-Count", "abc");
        var e = assertThrows(NumberFormatException.class, () -> request.getIntHeader("X-Count"));
        assertEquals("For input string: \"abc\"", e.getMessage());
    }
}

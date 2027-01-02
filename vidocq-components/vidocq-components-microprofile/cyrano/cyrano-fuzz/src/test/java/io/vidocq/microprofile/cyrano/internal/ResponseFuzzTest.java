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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.SSLSession;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

import io.vidocq.microprofile.cyrano.internal.gen.ClientProxyRegistry;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.Response;

/**
 * Whatever status, headers and body a server answers, a client call gives the response or fails as MP Rest Client 4.0
 * says, with a {@link WebApplicationException} for a status of 400 or above, and with nothing else.
 */
class ResponseFuzzTest {

    public interface Remote {
        @GET
        Response response();

        @GET
        @Path("/dto")
        Dto dto();
    }

    /** Fields without accessors, which JSON-B leaves alone and Cyrano fills from the body. */
    public static class Dto {
        private String name;
        private int age;
        private Integer count;
        private long big;
        private boolean active;
    }

    private static final List<String> HEADERS =
            List.of("Location", "Content-Type", "Content-Length", "Allow", "Content-Language", "Retry-After", "Link");

    private static HttpResponse<String> answer;
    private static final Remote CLIENT = client();

    @DictionaryEntries({"http://", "/", "%", "%zz", " ", "[", "]", "{", "}", "|", "^", "\"", "#", "?", ",", ";", "="})
    @FuzzTest
    void headers(FuzzedDataProvider data) {
        int status = data.consumeInt(200, 999);
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : HEADERS) {
            if (data.consumeBoolean()) {
                headers.put(name, headerValue(data.consumeString(64)));
            }
        }
        answer = answer(status, headers, "body");

        Response response;
        if (status >= 400) {
            try {
                CLIENT.response();
                throw new AssertionError("no exception for " + status);
            } catch (WebApplicationException e) {
                response = e.getResponse();
            }
        } else {
            response = CLIENT.response();
        }

        assertEquals(status, response.getStatus());
        assertStatusInfo(status, response.getStatusInfo());
        headers.forEach((name, value) -> assertEquals(value, response.getHeaderString(name), name));
        assertEquals(uriOrNull(headers.get("Location")), response.getLocation());
    }

    /** The charset of a body is that of the {@code charset} parameter of its media type (RFC 9110, 8.3.1). */
    @FuzzTest
    void contentType(FuzzedDataProvider data) {
        if (data.consumeBoolean()) {
            assertNotNull(BoundedStringBody.charsetOf(
                    httpHeaders(Map.of("Content-Type", headerValue(data.consumeRemainingAsString())))));
            return;
        }
        StringBuilder type = new StringBuilder("text/plain");
        Charset expected = UTF_8;
        boolean declared = false;
        for (int i = data.consumeInt(0, 4); i > 0; i--) {
            type.append(data.pickValue(new String[] {";", "; ", " ; "}));
            switch (data.consumeInt(0, 3)) {
                case 0 -> type.append("x-charset=UTF-16BE");
                case 1 -> type.append("title=\"a \\\" ; charset=UTF-16BE\"");
                case 2 -> type.append("boundary=abc");
                default -> {
                    if (declared) {
                        type.append("level=1");
                        continue;
                    }
                    declared = true;
                    Charset charset = data.pickValue(new Charset[] {UTF_8, ISO_8859_1, US_ASCII, UTF_16BE, null});
                    String name = charset == null ? "no-such-charset" : charset.name();
                    String quote = data.consumeBoolean() ? "\"" : "";
                    type.append(data.pickValue(new String[] {"charset", "CHARSET", "Charset"}))
                            .append('=').append(quote).append(name).append(quote);
                    expected = charset == null ? UTF_8 : charset;
                }
            }
        }
        assertEquals(expected, BoundedStringBody.charsetOf(httpHeaders(Map.of("Content-Type", type.toString()))),
                type.toString());
    }

    /**
     * A member of another type than the field it names leaves that field alone, as JSON-B does of a field it cannot
     * see: it neither fails the call nor writes another value.
     */
    @FuzzTest
    void jsonBody(FuzzedDataProvider data) {
        String[] values = {"\"12\"", "\"x\"", "\"\"", "12", "-1", "2147483648", "9000000000",
                "99999999999999999999", "1.5", "1e400", "true", "false", "null", "{}", "[1]"};
        Map<String, String> members = new LinkedHashMap<>();
        for (String field : new String[] {"name", "age", "count", "big", "active"}) {
            if (data.consumeBoolean()) {
                members.put(field, data.pickValue(values));
            }
        }
        StringBuilder body = new StringBuilder("{");
        members.forEach((name, value) -> body.append(body.length() > 1 ? "," : "")
                .append('"').append(name).append("\":").append(value));
        body.append('}');
        answer = answer(200, Map.of("Content-Type", "application/json"), body.toString());

        Dto dto = CLIENT.dto();

        assertEquals(number(members.get("age"), Integer.MIN_VALUE, Integer.MAX_VALUE), dto.age, body.toString());
        Long count = dto.count == null ? 0L : dto.count.longValue();
        assertEquals(number(members.get("count"), Integer.MIN_VALUE, Integer.MAX_VALUE), count, body.toString());
        assertEquals(number(members.get("big"), Long.MIN_VALUE, Long.MAX_VALUE), dto.big, body.toString());
        assertEquals("true".equals(members.get("active")), dto.active, body.toString());
        String name = members.get("name");
        if (name != null && name.startsWith("\"")) {
            assertEquals(name.substring(1, name.length() - 1), dto.name, body.toString());
        }
    }

    /** The whole number a JSON member gives a field of that range, 0 (the default) when it gives none. */
    private static long number(String json, long min, long max) {
        if (json == null || !(json.charAt(0) == '-' || Character.isDigit(json.charAt(0)))) {
            return 0;
        }
        var value = new java.math.BigDecimal(json);
        if (value.compareTo(java.math.BigDecimal.valueOf(min)) < 0
                || value.compareTo(java.math.BigDecimal.valueOf(max)) > 0) {
            return 0;
        }
        return value.longValue();
    }

    private static void assertStatusInfo(int status, Response.StatusType info) {
        assertNotNull(info, "status info of " + status);
        assertEquals(status, info.getStatusCode());
        assertEquals(Response.Status.Family.familyOf(status), info.getFamily());
        assertNotNull(info.getReasonPhrase());
    }

    private static URI uriOrNull(String value) {
        if (value == null) {
            return null;
        }
        try {
            return URI.create(value);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    /** What the HTTP client can put in a header value: visible ISO-8859-1 characters, spaces and tabs inside. */
    private static String headerValue(String any) {
        StringBuilder value = new StringBuilder();
        any.chars().filter(c -> c == ' ' || c == '\t' || (c > 0x20 && c < 0x7f) || (c >= 0x80 && c <= 0xff))
                .forEach(c -> value.append((char) c));
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
            end--;
        }
        return value.substring(start, end);
    }

    /** A client whose transport answers {@link #answer}, with a filter that reads what a filter may read. */
    private static Remote client() {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        ClientResponseFilter reader = (request, response) -> read(response);
        configuration.registerProvider(reader, Map.of(ClientResponseFilter.class, 5000));
        CyranoHttpTransport transport = new CyranoHttpTransport(HttpClient.newHttpClient()) {
            @Override
            public HttpResponse<String> send(HttpRequest request, Set<String> propagated) {
                return answer;
            }
        };
        var resolved = ClientProxyRegistry.resolve(Remote.class);
        var handler = new CyranoInvocationHandler(URI.create("http://localhost:1"), resolved.specs(), transport,
                configuration);
        return (Remote) resolved.instantiator().apply(handler);
    }

    private static void read(ClientResponseContext response) {
        assertStatusInfo(response.getStatus(), response.getStatusInfo());
        response.getAllowedMethods();
        response.getLanguage();
        response.getLength();
        response.getLocation();
        response.hasEntity();
    }

    private static HttpHeaders httpHeaders(Map<String, String> values) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        values.forEach((name, value) -> headers.put(name, List.of(value)));
        return HttpHeaders.of(headers, (name, value) -> true);
    }

    private static HttpResponse<String> answer(int status, Map<String, String> headers, String body) {
        HttpHeaders all = httpHeaders(headers);
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return status;
            }

            @Override
            public HttpRequest request() {
                return null;
            }

            @Override
            public Optional<HttpResponse<String>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return all;
            }

            @Override
            public String body() {
                return body;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return URI.create("http://localhost:1");
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }
}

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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An exception message Cassini writes quotes what the client sent as a {@link RequestText#excerpt} only: on one line,
 * at most 200 characters (vidocq-security-scans#47). The media type, the read error of a form body, the path no
 * resource matches and a malformed {@code Link} were quoted whole, line breaks included, into the message an
 * {@code ExceptionMapper} or a log line gets.
 */
class MessageExcerptTest {

    /** 10,000 characters, with a line break that would start a log line of its own. */
    private static final String LONG = "a\r\nX-Injected: 1 " + "x".repeat(10_000);
    private static final AtomicReference<String> SEEN = new AtomicReference<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void forget() {
        SEEN.set(null);
    }

    /** Records the message of the exception it maps, as an application's mapper or log line would see it. */
    @Provider
    public static final class Recorder implements ExceptionMapper<WebApplicationException> {
        @Override
        public Response toResponse(WebApplicationException exception) {
            SEEN.set(exception.getMessage());
            return exception.getResponse();
        }
    }

    @Path("form")
    public static class FormResource {
        @FormParam("f")
        String field;

        @POST
        @Path("param")
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String param(@FormParam("f") String value) {
            return value;
        }

        @POST
        @Path("field")
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String field() {
            return field;
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(FormResource.class, Recorder.class);
        }
    }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    private static void assertExcerpt(String message) {
        assertTrue(message != null && message.length() < 300, () -> "a bounded message: " + message);
        assertFalse(message.contains("\r") || message.contains("\n"), message);
    }

    @Test
    void aMediaTypeIsQuotedAsAnExcerpt() {
        var refused = assertThrows(IllegalArgumentException.class, () -> MediaTypes.parse("text/" + LONG + ";"));
        assertExcerpt(refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/form/param", "/form/field"})
    void theReadErrorOfAFormBodyIsQuotedAsAnExcerpt(String path) {
        InMemoryExchange exchange = send(InMemoryExchange.post(path, MediaType.APPLICATION_FORM_URLENCODED, "f=v")
                .failingBody("bad chunk " + LONG));
        assertEquals(400, exchange.status());
        assertExcerpt(SEEN.get());
    }

    @Test
    void thePathNoResourceMatchesIsQuotedAsAnExcerpt() {
        InMemoryExchange exchange = send(InMemoryExchange.get("/" + "x".repeat(10_000)));
        assertEquals(404, exchange.status());
        assertExcerpt(SEEN.get());
        assertTrue(SEEN.get().startsWith("No resource matches GET /xxx"), SEEN.get());
    }

    @Test
    void aMalformedLinkIsQuotedAsAnExcerpt() {
        var malformed = assertThrows(IllegalArgumentException.class, () -> Link.valueOf("<u" + LONG + ">>"));
        assertExcerpt(malformed.getMessage());
    }
}

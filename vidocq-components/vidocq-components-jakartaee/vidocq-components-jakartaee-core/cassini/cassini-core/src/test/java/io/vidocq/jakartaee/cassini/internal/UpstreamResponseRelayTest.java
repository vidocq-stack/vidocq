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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A resource method that calls another service through the typed client, and lets the {@code WebApplicationException} of
 * an error through, holds the response that service sent. Answering it as it is gave the caller of this server what a
 * third party chose: its headers, a {@code Set-Cookie} among them, and its body. The answer keeps the status, and
 * nothing else of an upstream response: an exception mapper may still give it a body.
 */
class UpstreamResponseRelayTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** A response as the client of another implementation builds it: a class of its own, with what the upstream sent. */
    private static final class Upstream extends Response {
        private final MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();

        Upstream() {
            headers.add("Set-Cookie", "session=planted");
            headers.add("Location", "https://elsewhere.example/");
        }

        @Override public int getStatus() { return 404; }
        @Override public StatusType getStatusInfo() { return Status.NOT_FOUND; }
        @Override public Object getEntity() { return "stack trace of the internal service"; }
        @Override public <T> T readEntity(Class<T> type) { return type.cast(getEntity()); }
        @Override public <T> T readEntity(GenericType<T> type) { return null; }
        @Override public <T> T readEntity(Class<T> type, Annotation[] annotations) { return readEntity(type); }
        @Override public <T> T readEntity(GenericType<T> type, Annotation[] annotations) { return null; }
        @Override public boolean hasEntity() { return true; }
        @Override public boolean bufferEntity() { return true; }
        @Override public void close() { /* nothing is open */ }
        @Override public MediaType getMediaType() { return MediaType.TEXT_HTML_TYPE; }
        @Override public Locale getLanguage() { return null; }
        @Override public int getLength() { return -1; }
        @Override public Set<String> getAllowedMethods() { return Set.of(); }
        @Override public Map<String, NewCookie> getCookies() { return Map.of(); }
        @Override public EntityTag getEntityTag() { return null; }
        @Override public Date getDate() { return null; }
        @Override public Date getLastModified() { return null; }
        @Override public URI getLocation() { return URI.create("https://elsewhere.example/"); }
        @Override public Set<Link> getLinks() { return Set.of(); }
        @Override public boolean hasLink(String relation) { return false; }
        @Override public Link getLink(String relation) { return null; }
        @Override public Link.Builder getLinkBuilder(String relation) { return null; }
        @Override public MultivaluedMap<String, Object> getMetadata() { return headers; }
        @Override public MultivaluedMap<String, String> getStringHeaders() {
            MultivaluedMap<String, String> out = new MultivaluedHashMap<>();
            headers.forEach((k, v) -> v.forEach(x -> out.add(k, String.valueOf(x))));
            return out;
        }
        @Override public String getHeaderString(String name) { return String.valueOf(headers.getFirst(name)); }
    }

    @Path("relay")
    public static class Relay {
        @GET
        @Path("upstream")
        public String upstream() {
            throw new NotFoundException(new Upstream());
        }

        @GET
        @Path("own")
        public String own() {
            throw new WebApplicationException(Response.status(404).header("X-Own", "yes").entity("ours").build());
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Relay.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void anUpstreamResponseIsAnsweredByItsStatusOnly() {
        InMemoryExchange exchange = get("/relay/upstream");

        assertEquals(404, exchange.status());
        assertNull(exchange.responseHeader("Set-Cookie"));
        assertNull(exchange.responseHeader("Location"));
        assertFalse(exchange.responseText().contains("stack trace"), exchange.responseText());
    }

    @Test
    void theResponseOfTheApplicationItselfIsAnsweredAsItIs() {
        InMemoryExchange exchange = get("/relay/own");

        assertEquals(404, exchange.status());
        assertEquals("yes", exchange.responseHeader("X-Own"));
        assertEquals("ours", exchange.responseText());
    }
}

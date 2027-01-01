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
package io.vidocq.jakartaee.cassini.internal.filter;

import io.vidocq.jakartaee.cassini.internal.EntityDescriptor;
import io.vidocq.jakartaee.cassini.internal.MessageBodyRegistry;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §7.2 {@code ReaderInterceptorContext.proceed()}: interceptors run first, then the terminal
 * reader, re-selected from the registry when the interceptors made it unsuitable.
 */
class CassiniReaderInterceptorContextTest {

    private static final String FROM_MARKER_READER = "from-marker-reader";
    private static final String HELLO = "hello";

    /** A reader that only accepts {@link Marker} and returns a fixed value. */
    static final class MarkerReader implements MessageBodyReader<Object> {
        @Override public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations,
                                            MediaType mediaType) {
            return type == Marker.class;
        }

        @Override public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations,
                                         MediaType mediaType,
                                         jakarta.ws.rs.core.MultivaluedMap<String, String> httpHeaders,
                                         InputStream entityStream) {
            return FROM_MARKER_READER;
        }
    }

    static final class Marker {
    }

    static final class Unknown {
    }

    @BeforeAll
    static void installRuntimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static InputStream body() {
        return new ByteArrayInputStream(HELLO.getBytes(StandardCharsets.UTF_8));
    }

    private static CassiniReaderInterceptorContext context(List<FilterEntry<ReaderInterceptor>> interceptors,
                                                           MessageBodyReader<?> terminal,
                                                           MessageBodyRegistry registry, Class<?> type) {
        return new CassiniReaderInterceptorContext(interceptors, terminal, registry,
                new EntityDescriptor(type, type, null, MediaType.TEXT_PLAIN_TYPE), new MultivaluedHashMap<>(), body());
    }

    @Test
    void readableTerminalIsUsed() throws IOException {
        var ctx = context(List.of(), new MarkerReader(), new MessageBodyRegistry(), Marker.class);

        assertEquals(FROM_MARKER_READER, ctx.proceed());
    }

    @Test
    void interceptorChangingTheTypeMakesTheRegistryPickAnotherReader() throws IOException {
        ReaderInterceptor toString = c -> {
            c.setType(String.class);
            c.setGenericType(String.class);
            return c.proceed();
        };
        var ctx = context(List.of(FilterEntry.of(toString)), new MarkerReader(), new MessageBodyRegistry(),
                Marker.class);

        assertEquals(HELLO, ctx.proceed());
    }

    @Test
    void withoutRegistryTheTerminalIsUsedEvenWhenNotReadable() throws IOException {
        var ctx = context(List.of(), new MarkerReader(), null, String.class);

        assertEquals(FROM_MARKER_READER, ctx.proceed());
    }

    @Test
    void withoutTerminalNorRegistryTheEntityIsUnsupported() {
        var ctx = context(List.of(), null, null, String.class);

        var e = assertThrows(WebApplicationException.class, ctx::proceed);
        assertEquals(415, e.getResponse().getStatus());
    }

    @Test
    void withoutTerminalTheRegistryReaderIsUsed() throws IOException {
        var ctx = context(List.of(), null, new MessageBodyRegistry(), String.class);

        assertEquals(HELLO, ctx.proceed());
    }

    @Test
    void noReaderAnywhereIsUnsupported() {
        var ctx = context(List.of(), null, new MessageBodyRegistry(), Unknown.class);

        var e = assertThrows(WebApplicationException.class, ctx::proceed);
        assertEquals(415, e.getResponse().getStatus());
        assertTrue(e.getMessage().contains(Unknown.class.getName()));
    }

    /** What a reader does with the stream it gets. */
    @FunctionalInterface
    private interface StreamUse {
        Object apply(InputStream in) throws IOException;
    }

    private static MessageBodyReader<Object> readerUsing(StreamUse use) {
        return new MessageBodyReader<>() {
            @Override public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations,
                                                MediaType mediaType) {
                return true;
            }

            @Override public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations,
                                             MediaType mediaType,
                                             jakarta.ws.rs.core.MultivaluedMap<String, String> httpHeaders,
                                             InputStream entityStream) throws IOException {
                return use.apply(entityStream);
            }
        };
    }

    /** An interceptor that sets a stream of {@code size} bytes, as a decompressing one does. */
    private static ReaderInterceptor replacingWith(int size) {
        return c -> {
            c.setInputStream(new ByteArrayInputStream(new byte[size]));
            return c.proceed();
        };
    }

    private static Object readWithBound(long bound, int replacedSize, StreamUse use) throws IOException {
        return context(List.of(FilterEntry.of(replacingWith(replacedSize))), readerUsing(use),
                new MessageBodyRegistry(), String.class).boundReplacedStream(bound).proceed();
    }

    @Test
    void aReplacedStreamReadByteByByteFailsWithA413AtTheFirstBytePastTheBound() {
        StreamUse oneByteAtATime = in -> {
            int count = 0;
            while (in.read() >= 0) count++;
            return count;
        };

        var failure = assertThrows(WebApplicationException.class, () -> readWithBound(5, 6, oneByteAtATime));

        assertEquals(413, failure.getResponse().getStatus());
    }

    @Test
    void aReplacedStreamWithinTheBoundIsReadWhole() throws IOException {
        StreamUse oneByteAtATime = in -> {
            int count = 0;
            while (in.read() >= 0) count++;
            return count;
        };

        assertEquals(5, readWithBound(5, 5, oneByteAtATime));
        assertEquals(5, readWithBound(5, 5, in -> in.readAllBytes().length));
    }

    @Test
    void skippingPastTheBoundOfAReplacedStreamFailsWithA413() throws IOException {
        assertEquals(3L, readWithBound(5, 100, in -> in.skip(3)));

        var failure = assertThrows(WebApplicationException.class, () -> readWithBound(5, 100, in -> in.skip(100)));

        assertEquals(413, failure.getResponse().getStatus());
    }

    @Test
    void aBoundedReplacedStreamCannotBeMarked() throws IOException {
        assertFalse((boolean) readWithBound(5, 3, InputStream::markSupported));
    }

    @Test
    void theStreamTheContextWasBuiltWithReachesTheReaderAsItIs() throws IOException {
        InputStream[] seen = new InputStream[1];
        var ctx = new CassiniReaderInterceptorContext(List.of(), readerUsing(in -> {
            seen[0] = in;
            return "read";
        }), new MessageBodyRegistry(), new EntityDescriptor(String.class, String.class, null, MediaType.TEXT_PLAIN_TYPE),
                new MultivaluedHashMap<>(), body()).boundReplacedStream(2);

        assertEquals("read", ctx.proceed());
        assertTrue(seen[0] instanceof ByteArrayInputStream, "the request body bound already covers it: " + seen[0]);
    }
}

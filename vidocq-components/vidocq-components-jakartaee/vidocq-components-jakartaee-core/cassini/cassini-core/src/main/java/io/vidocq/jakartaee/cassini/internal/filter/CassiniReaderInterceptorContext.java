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
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.List;

/**
 * {@link ReaderInterceptor} chain → terminal MBR.readFrom §7.2.
 */
public final class CassiniReaderInterceptorContext implements ReaderInterceptorContext {

    private final List<FilterEntry<ReaderInterceptor>> interceptors;
    private int index = 0;

    @SuppressWarnings("rawtypes")
    private final MessageBodyReader terminal;
    private final MessageBodyRegistry registry;
    private final MultivaluedMap<String, String> headers;
    private RequestProperties properties = RequestProperties.of(null);
    private InputStream stream;
    /** The stream the context was built with, which the request body bound already covers. */
    private final InputStream original;
    /** At most this many bytes of a stream an interceptor set reach the reader; 0: no bound. */
    private long replacedBound;
    private Class<?> type;
    private Type genericType;
    private Annotation[] annotations;
    private MediaType mediaType;

    @SuppressWarnings("rawtypes")
    public CassiniReaderInterceptorContext(List<FilterEntry<ReaderInterceptor>> interceptors,
                                           MessageBodyReader terminal, MessageBodyRegistry registry,
                                           EntityDescriptor entity,
                                           MultivaluedMap<String, String> headers, InputStream stream) {
        this.interceptors = interceptors;
        this.terminal = terminal;
        this.registry = registry;
        this.type = entity.type();
        this.genericType = entity.genericType();
        this.annotations = entity.annotations() == null ? new Annotation[0] : entity.annotations();
        this.mediaType = entity.mediaType();
        this.headers = headers;
        this.stream = stream;
        this.original = stream;
    }

    /**
     * Bounds what a stream that an interceptor set hands to the reader: a decompressing interceptor expands a body
     * that the request bound let through, and the built-in readers read a stream whole. One byte past the bound is
     * a {@code 413}.
     *
     * @param maxBytes the bound, in bytes; 0 for none
     * @return this context
     */
    public CassiniReaderInterceptorContext boundReplacedStream(long maxBytes) {
        this.replacedBound = maxBytes;
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Object proceed() throws IOException {
        if (index < interceptors.size()) {
            ReaderInterceptor i = interceptors.get(index++).instance();
            return i.aroundReadFrom(this);
        }
        InputStream in = replacedBound > 0 && stream != original ? new BoundedStream(stream, replacedBound) : stream;
        return selectReader().readFrom(type, genericType, annotations, mediaType, headers, in);
    }

    /** A stream that fails with a {@code 413} at the first byte past its bound. */
    private static final class BoundedStream extends java.io.FilterInputStream {
        private final long bound;
        private long read;

        BoundedStream(InputStream in, long bound) {
            super(in);
            this.bound = bound;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count(1);
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            // At most one byte past the bound, so that a larger stream is told apart without being kept.
            int n = super.read(buffer, offset, (int) Math.min(length, bound - read + 1));
            if (n > 0) count(n);
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(Math.min(n, bound - read + 1));
            if (skipped > 0) count(skipped);
            return skipped;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        private void count(long n) {
            read += n;
            if (read > bound) {
                throw new jakarta.ws.rs.WebApplicationException("The request entity is larger than " + bound
                        + " bytes (system property io.vidocq.cassini.maxEntitySize)", 413);
            }
        }
    }

    /** §7.2: setType may have changed the target type; re-select
     *  an MBR compatible with the current parameters. The initial terminal
     *  may be null if no MBR was found during the initial scan — in that
     *  case we rely entirely on the registry (interceptors may have
     *  rewritten type/mediaType to match a different MBR). */
    @SuppressWarnings("rawtypes")
    private MessageBodyReader selectReader() {
        if (registry == null) {
            if (terminal == null) throw new jakarta.ws.rs.WebApplicationException(
                    "No MessageBodyReader and no registry available", 415);
            // No registry for fallback; try the initial terminal anyway.
            return terminal;
        }
        if (terminal != null && terminal.isReadable(type, genericType, annotations, mediaType)) return terminal;
        MessageBodyReader r = registry.findReader(type, genericType, annotations, mediaType)
                .orElse(terminal);
        if (r == null) throw new jakarta.ws.rs.WebApplicationException(
                "No MessageBodyReader for " + type.getName()
                        + " / " + (mediaType == null ? "*/*" : mediaType.toString()), 415);
        return r;
    }

    @Override public Object getProperty(String name) { return properties.get(name); }
    @Override public java.util.Collection<String> getPropertyNames() { return properties.names(); }
    @Override public void setProperty(String name, Object value) { properties.set(name, value); }
    @Override public void removeProperty(String name) { properties.remove(name); }

    /**
     * Makes this context read and write the properties of the request of {@code exchange}, the store the filters
     * share (JAX-RS 4.0 {@code InterceptorContext#getProperty}: the properties of the current exchange). Without
     * it the context keeps a store of its own.
     *
     * @return this context
     */
    public CassiniReaderInterceptorContext shareProperties(CassiniHttpExchange exchange) {
        this.properties = RequestProperties.of(exchange);
        return this;
    }


    @Override public Annotation[] getAnnotations() { return annotations; }
    @Override public void setAnnotations(Annotation[] a) {
        if (a == null) throw new NullPointerException("annotations is null");
        this.annotations = a;
    }
    @Override public Class<?> getType() { return type; }
    @Override public void setType(Class<?> t) { this.type = t; }
    @Override public Type getGenericType() { return genericType; }
    @Override public void setGenericType(Type t) { this.genericType = t; }
    @Override public MediaType getMediaType() { return mediaType; }
    @Override public void setMediaType(MediaType m) { this.mediaType = m; }

    @Override public InputStream getInputStream() { return stream; }
    @Override public void setInputStream(InputStream is) { this.stream = is; }
    @Override public MultivaluedMap<String, String> getHeaders() { return headers; }
}

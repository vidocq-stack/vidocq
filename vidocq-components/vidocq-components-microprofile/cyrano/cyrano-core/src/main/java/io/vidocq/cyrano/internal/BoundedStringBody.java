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
package io.vidocq.cyrano.internal;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Reads a response body into a {@code String}, as {@link HttpResponse.BodyHandlers#ofString()} does, but no further
 * than a maximum number of bytes. A body that declares a longer {@code Content-Length}, or that streams past the
 * maximum, cancels the exchange and fails it with an {@link IOException} that names the maximum: a server cannot fill
 * the heap with one response.
 */
final class BoundedStringBody implements HttpResponse.BodyHandler<String> {

    private static final String CHARSET = "charset=";

    private final long maxBytes;

    BoundedStringBody(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    public HttpResponse.BodySubscriber<String> apply(HttpResponse.ResponseInfo info) {
        HttpHeaders headers = info.headers();
        long declared;
        try {
            declared = headers.firstValueAsLong("Content-Length").orElse(-1L);
        } catch (NumberFormatException _) {
            declared = -1L;
        }
        return new Limited(HttpResponse.BodySubscribers.ofString(charsetOf(headers)), maxBytes, declared);
    }

    /** The charset parameter of the {@code Content-Type}, UTF-8 when there is none or the JVM does not know it. */
    static Charset charsetOf(HttpHeaders headers) {
        String type = headers.firstValue("Content-Type").orElse("");
        int at = type.toLowerCase(Locale.ROOT).indexOf(CHARSET);
        if (at < 0) {
            return StandardCharsets.UTF_8;
        }
        int start = at + CHARSET.length();
        int end = type.indexOf(';', start);
        String name = (end < 0 ? type.substring(start) : type.substring(start, end)).strip();
        if (name.length() >= 2 && name.charAt(0) == '"' && name.charAt(name.length() - 1) == '"') {
            name = name.substring(1, name.length() - 1);
        }
        try {
            return Charset.forName(name);
        } catch (IllegalArgumentException _) {
            return StandardCharsets.UTF_8;
        }
    }

    /**
     * Counts the bytes before handing them to the string subscriber. Signals arrive one at a time (the
     * {@code HttpClient} serializes them), so the counters need no synchronization.
     */
    private static final class Limited implements HttpResponse.BodySubscriber<String> {

        private final HttpResponse.BodySubscriber<String> delegate;
        private final long maxBytes;
        private final long declared;
        private Flow.Subscription upstream;
        private long received;
        private boolean failed;

        Limited(HttpResponse.BodySubscriber<String> delegate, long maxBytes, long declared) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
            this.declared = declared;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            upstream = subscription;
            delegate.onSubscribe(subscription);
            if (declared > maxBytes) {
                fail("declares " + declared + " bytes, more");
            }
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (failed) {
                return;
            }
            for (ByteBuffer buffer : item) {
                received += buffer.remaining();
            }
            if (received > maxBytes) {
                fail("has more bytes");
            } else {
                delegate.onNext(item);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!failed) {
                delegate.onError(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!failed) {
                delegate.onComplete();
            }
        }

        @Override
        public CompletionStage<String> getBody() {
            return delegate.getBody();
        }

        private void fail(String what) {
            failed = true;
            upstream.cancel();
            delegate.onError(new IOException("The response body " + what + " than the maximum of " + maxBytes
                    + " bytes (client property " + CyranoHttpTransport.MAX_RESPONSE_BODY_BYTES_PROPERTY + ")"));
        }
    }
}

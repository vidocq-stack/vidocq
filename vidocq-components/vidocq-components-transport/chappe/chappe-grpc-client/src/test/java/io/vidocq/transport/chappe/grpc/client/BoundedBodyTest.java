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
package io.vidocq.transport.chappe.grpc.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/** The response body subscriber of {@link GrpcWebClient}, driven by hand: no socket, no timing. */
class BoundedBodyTest {

    private final AtomicInteger cancels = new AtomicInteger();
    private final AtomicLong requested = new AtomicLong();
    private final Flow.Subscription subscription = new Flow.Subscription() {
        @Override
        public void request(long n) {
            requested.addAndGet(n);
        }

        @Override
        public void cancel() {
            cancels.incrementAndGet();
        }
    };

    @Test
    void aBinaryBodyWithinTheLimitIsCollectedWhole() {
        var body = subscribed(new GrpcWebClient.BoundedBody(null, 4, Duration.ZERO));
        body.onNext(List.of(bytes("ab"), bytes("cd")));
        body.onComplete();

        assertArrayEquals(bytes("abcd").array(), result(body));
        assertEquals(Long.MAX_VALUE, requested.get());
        assertEquals(0, cancels.get());
    }

    @Test
    void theFirstBufferPastTheLimitEndsTheBodyAndTheRestOfItsListIsDropped() {
        var body = subscribed(new GrpcWebClient.BoundedBody(null, 3, Duration.ZERO));
        body.onNext(List.of(bytes("ab"), bytes("cd"), bytes("ef")));
        // Whatever comes after the end is ignored.
        body.onNext(List.of(bytes("gh")));
        body.onComplete();
        body.onError(new IOException("late"));

        assertNull(result(body));
        assertEquals(1, cancels.get());
    }

    @Test
    void aTextBodyIsDecodedAndBoundedOnItsDecodedSize() {
        var within = subscribed(new GrpcWebClient.BoundedBody(new GrpcWebClient.Base64Chunks(), 3, Duration.ZERO));
        within.onNext(List.of(bytes("YQ=="), bytes("YmM=")));
        within.onComplete();
        assertArrayEquals(bytes("abc").array(), result(within));

        var over = subscribed(new GrpcWebClient.BoundedBody(new GrpcWebClient.Base64Chunks(), 2, Duration.ZERO));
        over.onNext(List.of(bytes("YQ=="), bytes("YmM="), bytes("ZA==")));
        assertNull(result(over));
        assertEquals(1, cancels.get());
    }

    @Test
    void aTextBodyPastTheLimitOnItsUnpaddedEndIsTooLarge() {
        var body = subscribed(new GrpcWebClient.BoundedBody(new GrpcWebClient.Base64Chunks(), 3, Duration.ZERO));
        body.onNext(List.of(bytes("YWJjZA")));
        body.onComplete();

        assertNull(result(body));
    }

    @Test
    void aTextBodyThatIsNotBase64FailsWithAnIoExceptionAndCancels() {
        var body = subscribed(new GrpcWebClient.BoundedBody(new GrpcWebClient.Base64Chunks(), 10, Duration.ZERO));
        body.onNext(List.of(bytes("AB=C")));

        assertInstanceOf(IOException.class, failure(body));
        assertEquals(1, cancels.get());
    }

    @Test
    void aTextBodyEndingOnASingleCharacterFailsWithAnIoException() {
        var body = subscribed(new GrpcWebClient.BoundedBody(new GrpcWebClient.Base64Chunks(), 10, Duration.ZERO));
        body.onNext(List.of(bytes("YWJjZ")));
        body.onComplete();

        assertInstanceOf(IOException.class, failure(body));
    }

    @Test
    void aFailureOfTheExchangeFailsTheBody() {
        var body = subscribed(new GrpcWebClient.BoundedBody(null, 10, Duration.ZERO));
        var cause = new IOException("reset");
        body.onError(cause);

        assertSame(cause, failure(body));
    }

    @Test
    void aBodyNotCompleteWithinItsTimeoutEndsWithNullAndCancels() throws Exception {
        var body = subscribed(new GrpcWebClient.BoundedBody(null, 10, Duration.ofMillis(20)));
        body.onNext(List.of(bytes("ab")));

        assertNull(body.getBody().toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertTrue(cancels.get() >= 1, "the exchange was not cancelled");
    }

    @Test
    void aTimeoutTooLongForNanosecondsIsSaturatedNotFailed() {
        var body = subscribed(new GrpcWebClient.BoundedBody(null, 10, ChronoUnit.FOREVER.getDuration()));
        body.onNext(List.of(bytes("ab")));
        body.onComplete();

        assertArrayEquals(bytes("ab").array(), result(body));
    }

    private GrpcWebClient.BoundedBody subscribed(GrpcWebClient.BoundedBody body) {
        body.onSubscribe(subscription);
        return body;
    }

    private static byte[] result(GrpcWebClient.BoundedBody body) {
        CompletableFuture<byte[]> future = body.getBody().toCompletableFuture();
        assertTrue(future.isDone(), "the body has not ended");
        return future.join();
    }

    private static Throwable failure(GrpcWebClient.BoundedBody body) {
        CompletableFuture<byte[]> future = body.getBody().toCompletableFuture();
        return assertThrows(ExecutionException.class, future::get).getCause();
    }

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
    }
}

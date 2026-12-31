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
package io.vidocq.microprofile.humboldt.exporter.otlp.http.internal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryEntries;
import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * What a collector answers: the body is read and kept within its bounds, whatever its chunks, and a text of the
 * collector goes into one log line of bounded length.
 */
class CollectorTextFuzzTest {

    private static final int LOGGED = OtlpHttpSender.LOGGED_TEXT_LIMIT;
    private static final Pattern CUT = Pattern.compile("(.*)\\.\\.\\. \\((\\d+) more characters\\)");

    @DictionaryEntries({"\r", "\t", "\\", "\\u", "\u001b", "\u0085", "\u2028", "\u2029", "... (1 more characters)"})
    @FuzzTest
    void loggedText(byte[] input) {
        String text = new String(input, UTF_8);
        check(text);
        check(text.repeat(1 + 2 * LOGGED / (text.length() + 1)));
    }

    @FuzzTest
    void responseBody(FuzzedDataProvider data) {
        int status = data.consumeInt(100, 599);
        boolean success = status >= 200 && status < 300;
        long limit = success ? OtlpHttpSender.ResponsePrefix.DISCARDED_BODY_LIMIT
                : OtlpHttpSender.ResponsePrefix.ERROR_BODY_LIMIT;
        var prefix = OtlpHttpSender.ResponsePrefix.forStatus(status);
        var subscription = new Subscription();
        prefix.onSubscribe(subscription);

        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        for (int chunks = data.consumeInt(0, 12); chunks > 0 && !subscription.cancelled; chunks--) {
            byte[] pattern = data.consumeBytes(data.consumeInt(1, 64));
            int times = data.consumeInt(0, 512);
            ByteArrayOutputStream chunk = new ByteArrayOutputStream();
            for (int i = 0; i < times; i++) {
                chunk.writeBytes(pattern);
            }
            sent.writeBytes(chunk.toByteArray());
            prefix.onNext(List.of(ByteBuffer.wrap(chunk.toByteArray()), ByteBuffer.wrap(new byte[0])));
        }
        byte[] body = sent.toByteArray();
        assertEquals(body.length > limit, subscription.cancelled);
        // a chunk already on its way when the subscription was cancelled changes nothing
        String kept = prefix.text();
        if (subscription.cancelled) {
            prefix.onNext(List.of(ByteBuffer.wrap(new byte[100])));
            assertEquals(kept, prefix.text());
        }
        prefix.onComplete();

        String read = prefix.getBody().toCompletableFuture().join();
        int expected = success ? 0 : Math.min(body.length, OtlpHttpSender.ResponsePrefix.ERROR_BODY_LIMIT);
        assertEquals(new String(body, 0, expected, UTF_8), read);
        assertEquals(status, prefix.statusCode());
        check(read);
    }

    private static void check(String text) {
        String logged = OtlpHttpSender.loggable(text);
        assertTrue(logged.length() <= 6 * LOGGED + 40, () -> logged.length() + " characters");
        logged.chars().forEach(c -> assertFalse(Character.isISOControl(c) || c == 0x2028 || c == 0x2029, logged));
        if (text.length() <= LOGGED) {
            assertEquals(text, unescape(logged));
            return;
        }
        Matcher cut = CUT.matcher(logged);
        assertTrue(cut.matches(), logged);
        assertEquals(text.substring(0, LOGGED), unescape(cut.group(1)));
        assertEquals(text.length() - LOGGED, Integer.parseInt(cut.group(2)));
    }

    private static String unescape(String logged) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < logged.length(); i++) {
            char c = logged.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            char next = logged.charAt(++i);
            switch (next) {
                case '\\' -> out.append('\\');
                case 'r' -> out.append('\r');
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'u' -> {
                    out.append((char) Integer.parseInt(logged.substring(i + 1, i + 5), 16));
                    i += 4;
                }
                default -> throw new AssertionError("escape \\" + next + " in " + logged);
            }
        }
        return out.toString();
    }

    private static final class Subscription implements Flow.Subscription {
        private boolean cancelled;

        @Override
        public void request(long n) {
            // every chunk is pushed
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}

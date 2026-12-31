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
package io.vidocq.microprofile.humboldt.propagator.w3c;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;

import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Canonical W3C TraceContext + Baggage composite used by Humboldt.
 *
 * <p>It composes OpenTelemetry's {@code W3CTraceContextPropagator} with the baggage propagator of
 * {@link #baggage()}.</p>
 *
 * <p>Spec: <a href="https://www.w3.org/TR/trace-context/">W3C TraceContext</a>
 * and <a href="https://www.w3.org/TR/baggage/">W3C Baggage</a>.</p>
 */
public final class W3CPropagators {

    private W3CPropagators() {}

    /**
     * @return the composite W3C propagators (traceparent + tracestate + baggage).
     */
    public static ContextPropagators get() {
        return Holder.INSTANCE;
    }

    /**
     * @return the underlying composite {@link TextMapPropagator}, useful for
     *         registering it in another {@code ContextPropagators}.
     */
    public static TextMapPropagator textMap() {
        return Holder.TEXT_MAP;
    }

    /**
     * The W3C baggage propagator of the composite: OpenTelemetry's, with three differences. A value with an unpaired
     * surrogate is sent with U+FFFD in its place, where the bare one throws. An entry whose key is not a token is not
     * sent, where the bare one writes a key that holds a separator as it stands. A member of a header that cannot be
     * read is left out without a word, where the bare one logs a warning for each.
     *
     * @return that propagator
     */
    public static TextMapPropagator baggage() {
        return Holder.BAGGAGE;
    }

    private static final class Holder {
        static final TextMapPropagator BAGGAGE = new GuardedBaggagePropagator();
        static final TextMapPropagator TEXT_MAP = TextMapPropagator.composite(
                W3CTraceContextPropagator.getInstance(),
                BAGGAGE);
        static final ContextPropagators INSTANCE = ContextPropagators.create(TEXT_MAP);
    }

    private static final class GuardedBaggagePropagator implements TextMapPropagator {

        private static final TextMapPropagator W3C = W3CBaggagePropagator.getInstance();

        /** A longer header is dropped without being read. */
        private static final int MAX_HEADER_LENGTH = 8192;

        /** RFC 9110, 5.6.2: what a baggage key is made of. */
        private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

        @Override
        public Collection<String> fields() {
            return W3C.fields();
        }

        @Override
        public <C> void inject(Context context, C carrier, TextMapSetter<C> setter) {
            W3C.inject(context == null ? null : sendable(context), carrier, setter);
        }

        @Override
        public <C> Context extract(Context context, C carrier, TextMapGetter<C> getter) {
            return W3C.extract(context, carrier, getter == null ? null : readable(getter));
        }

        private static Context sendable(Context context) {
            Baggage baggage = Baggage.fromContext(context);
            if (baggage.asMap().entrySet().stream().allMatch(entry -> TOKEN.matcher(entry.getKey()).matches()
                    && entry.getValue().getValue().codePoints().noneMatch(GuardedBaggagePropagator::isSurrogate))) {
                return context;
            }
            BaggageBuilder sent = Baggage.builder();
            baggage.forEach((key, entry) -> {
                if (TOKEN.matcher(key).matches()) {
                    sent.put(key, repair(entry.getValue()), entry.getMetadata());
                }
            });
            return context.with(sent.build());
        }

        // codePoints() joins a surrogate pair: what is left in the surrogate range had no partner.
        private static boolean isSurrogate(int codePoint) {
            return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
        }

        private static String repair(String value) {
            return value.codePoints()
                    .map(codePoint -> isSurrogate(codePoint) ? 0xFFFD : codePoint)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                    .toString();
        }

        private static <C> TextMapGetter<C> readable(TextMapGetter<C> getter) {
            return new TextMapGetter<>() {
                @Override
                public String get(C carrier, String key) {
                    return silenced(getter.get(carrier, key));
                }

                @Override
                public Iterator<String> getAll(C carrier, String key) {
                    Iterator<String> headers = getter.getAll(carrier, key);
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return headers.hasNext();
                        }

                        @Override
                        public String next() {
                            return silenced(headers.next());
                        }
                    };
                }
            };
        }

        /**
         * The header with each member the parser would warn about blanked out: spaces are skipped in silence, and keep
         * the length the limit is measured on.
         */
        private static String silenced(String header) {
            if (header == null || header.length() > MAX_HEADER_LENGTH
                    || (header.indexOf('%') < 0 && header.indexOf(';') < 0)) {
                return header;
            }
            return Arrays.stream(header.split(",", -1))
                    .map(member -> unreadable(member) ? " ".repeat(member.length()) : member)
                    .collect(Collectors.joining(","));
        }

        // The parser warns about two things: an escape it cannot decode, and metadata with a forbidden character.
        private static boolean unreadable(String member) {
            int equals = member.indexOf('=');
            if (equals < 0) return false;
            int semicolon = member.indexOf(';', equals);
            String value = member.substring(equals + 1, semicolon < 0 ? member.length() : semicolon).strip();
            return hasBadEscape(value)
                    || (semicolon >= 0 && !member.substring(semicolon + 1).trim().chars()
                            .allMatch(GuardedBaggagePropagator::isMetadataCharacter));
        }

        // A % the value ends on, or one hexadecimal digit after it, is decoded; any other character is not.
        private static boolean hasBadEscape(String value) {
            for (int percent = value.indexOf('%'); percent >= 0; percent = value.indexOf('%', percent + 3)) {
                for (int i = percent + 1; i < Math.min(percent + 3, value.length()); i++) {
                    if (Character.digit(value.charAt(i), 16) < 0) return true;
                }
            }
            return false;
        }

        private static boolean isMetadataCharacter(int c) {
            return c == '\t' || (c >= 0x20 && c < 0x7f && c != '"' && c != ',' && c != '\\');
        }
    }
}

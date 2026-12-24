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
package io.vidocq.humboldt.propagator.w3c;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;

import java.util.Collection;

/**
 * Canonical W3C TraceContext + Baggage composite used by Humboldt.
 *
 * <p>Equivalent to:</p>
 * <pre>{@code
 * ContextPropagators.create(
 *     TextMapPropagator.composite(
 *         W3CTraceContextPropagator.getInstance(),
 *         W3CBaggagePropagator.getInstance()));
 * }</pre>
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
     * @return the W3C baggage propagator of the composite: OpenTelemetry's, which also injects a value that holds an
     *         unpaired surrogate, with U+FFFD in its place, where the bare one throws.
     */
    public static TextMapPropagator baggage() {
        return Holder.BAGGAGE;
    }

    private static final class Holder {
        static final TextMapPropagator BAGGAGE = new EncodableBaggagePropagator();
        static final TextMapPropagator TEXT_MAP = TextMapPropagator.composite(
                W3CTraceContextPropagator.getInstance(),
                BAGGAGE);
        static final ContextPropagators INSTANCE = ContextPropagators.create(TEXT_MAP);
    }

    /** A value is percent-encoded from its UTF-8 bytes, and an unpaired surrogate has none. */
    private static final class EncodableBaggagePropagator implements TextMapPropagator {

        private static final TextMapPropagator W3C = W3CBaggagePropagator.getInstance();

        @Override
        public Collection<String> fields() {
            return W3C.fields();
        }

        @Override
        public <C> void inject(Context context, C carrier, TextMapSetter<C> setter) {
            W3C.inject(context == null ? null : encodable(context), carrier, setter);
        }

        @Override
        public <C> Context extract(Context context, C carrier, TextMapGetter<C> getter) {
            return W3C.extract(context, carrier, getter);
        }

        private static Context encodable(Context context) {
            Baggage baggage = Baggage.fromContext(context);
            if (baggage.asMap().values().stream().noneMatch(entry -> hasUnpairedSurrogate(entry.getValue()))) {
                return context;
            }
            BaggageBuilder repaired = Baggage.builder();
            baggage.forEach((key, entry) -> repaired.put(key, repair(entry.getValue()), entry.getMetadata()));
            return context.with(repaired.build());
        }

        // codePoints() joins a surrogate pair: what is left in the surrogate range had no partner.
        private static boolean isSurrogate(int codePoint) {
            return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
        }

        private static boolean hasUnpairedSurrogate(String value) {
            return value.codePoints().anyMatch(EncodableBaggagePropagator::isSurrogate);
        }

        private static String repair(String value) {
            return value.codePoints()
                    .map(codePoint -> isSurrogate(codePoint) ? 0xFFFD : codePoint)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                    .toString();
        }
    }
}

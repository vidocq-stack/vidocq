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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonGenerationException;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The adapters and serializers one {@code toJson} is running, each with the instance it writes (BUG-20261210-165). A
 * codec that hands back a value holding the instance it writes ({@code ctx.serialize(List.of(value), g)}), a
 * serializer of the configuration that hands back the instance itself, or an adapter that returns a value holding it
 * ({@code Map.of("w", value)}) met that instance again, ran again, and so on until the stack overflowed: the write
 * ended in the {@code JsonbException} of BUG-20261206-109, "nested too deeply". {@link #enter} counts the calls of
 * a codec with an instance it is writing already, one inside the other, and refuses the one past
 * {@link #MAX_REENTRIES}, naming the codec and the class.
 *
 * <p>A codec may meet again, once, the instance it is writing, and stop there: a serializer or an adapter that keeps
 * the nodes it has seen and writes a reference to a node it meets again breaks a cycle of the graph by itself, and is
 * written as before. A codec that does not stop meets the instance again at each level, and is refused after a few,
 * long before the stack overflows.</p>
 *
 * <p>The calls are bound once per {@code toJson}, by {@link #CURRENT}: a nested codec call adds no stack frame of its
 * own, so a deep chain of instances written by a codec (a box holding a box) goes as deep as before. A codec run
 * outside a {@code toJson} of this implementation is not guarded. The same instance written twice one after the other,
 * or two instances along a chain, is no cycle: an instance is the codec's only while it writes it.</p>
 *
 * <p>Public for {@code JsonbCodecCalls}, through which the generated bindings guard their codecs too
 * (BUG-20261211-31): the package is not exported.</p>
 */
public final class CodecCalls {

    /** The calls of the {@code toJson} running on this thread. */
    static final ScopedValue<CodecCalls> CURRENT = ScopedValue.newInstance();

    /**
     * The calls of one codec with one instance, one inside the other, past which the next is refused: a codec that
     * breaks a cycle by itself comes back once.
     */
    static final int MAX_REENTRIES = 8;

    /**
     * The id of the thread of the {@code toJson}: a subtask forked inside a codec inherits the binding, not the
     * calls.
     */
    private final long threadId = Thread.currentThread().threadId();

    /** The calls running, each counting its own nested calls, made at the first one: most writes run no codec. */
    private Map<Call, Call> running;

    /** The message of the first refusal of this {@code toJson}, {@code null} while there is none. */
    private String refusal;

    /** Made by {@code ChampollionJsonb}, once per {@code toJson}. */
    CodecCalls() {
        // Nothing to set up: the map is made at the first codec call.
    }

    /**
     * Attaches to {@code failure}, the generator's failure that ends a {@code toJson}, the first refusal of that
     * {@code toJson}, as a suppressed {@code JsonbException} that names the codec (BUG-20261211-32). A codec that
     * catches the refusal and goes on may leave the document incomplete, and the generator fail on it; but another
     * codec may break the generator after one that recovered, and nothing tells the two apart: the failure keeps its
     * type and message, and the refusal comes with it.
     */
    JsonGenerationException withRefusal(JsonGenerationException failure) {
        if (refusal != null) {
            failure.addSuppressed(new JsonbException("A codec was refused earlier in this write: " + refusal));
        }
        return failure;
    }

    /** A codec writing an instance, of the calls {@code calls}: equal by the identity of both. */
    private static final class Call {
        private final CodecCalls calls;
        private final Object codec;
        private final Object value;
        /** The calls of {@link #codec} with {@link #value} running, one inside the other. */
        private int depth;
        /**
         * Refused once: refused again at once until the {@code toJson} ends. A codec that catches the refusal and
         * hands the instance back again would otherwise run again 8 levels deep, at each level, for each try.
         */
        private boolean refused;

        Call(CodecCalls calls, Object codec, Object value) {
            this.calls = calls;
            this.codec = codec;
            this.value = value;
        }

        // Identity on purpose: the same codec writing the same instance, not an equal one.
        @SuppressWarnings("ReferenceEquality")
        @Override
        public boolean equals(Object other) {
            return other instanceof Call call && call.codec == codec && call.value == value;
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(codec) + System.identityHashCode(value);
        }
    }

    /**
     * Records that {@code codec}, of class {@code codecClass}, writes {@code value}; returns what {@link #exit} takes,
     * {@code null} outside a {@code toJson} of this implementation.
     *
     * @throws JsonbException when {@code codec} is writing {@code value} {@link #MAX_REENTRIES} times already, one
     *                        call inside the other, or was refused already in this {@code toJson}: the value it hands
     *                        back, or returns, holds the instance it writes
     */
    public static Object enter(Object codec, Class<?> codecClass, Object value) {
        if (!CURRENT.isBound()) return null;
        CodecCalls calls = CURRENT.get();
        if (calls.threadId != Thread.currentThread().threadId()) return null;
        if (calls.running == null) calls.running = new HashMap<>();
        Call call = calls.running.computeIfAbsent(new Call(calls, codec, value), Function.identity());
        if (call.refused || call.depth == MAX_REENTRIES) {
            call.refused = true;
            String message = codecClass.getName() + " met again the instance of " + value.getClass().getName()
                    + " it is writing, " + MAX_REENTRIES + " times, one call inside the other: the value it hands back,"
                    + " or returns, holds the instance it writes";
            if (calls.refusal == null) calls.refusal = message;
            throw new JsonbException(message);
        }
        call.depth++;
        return call;
    }

    /**
     * Ends what {@link #enter} recorded; nothing for {@code null}. A refused call stays until the {@code toJson}
     * ends.
     */
    public static void exit(Object entered) {
        if (entered instanceof Call call) {
            call.depth--;
            if (call.depth == 0 && !call.refused) call.calls.running.remove(call);
        }
    }
}

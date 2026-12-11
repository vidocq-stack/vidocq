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
package io.vidocq.champollion.jsonb.internal;

import jakarta.json.bind.JsonbException;

import java.util.HashSet;
import java.util.Set;

/**
 * The adapters and serializers one {@code toJson} is running, each with the instance it writes (BUG-20261210-165). A
 * codec that hands back a value holding the instance it writes ({@code ctx.serialize(List.of(value), g)}), a
 * serializer of the configuration that hands back the instance itself, or an adapter that returns a value holding it
 * ({@code Map.of("w", value)}) met that instance again, ran again, and so on until the stack overflowed: the write
 * ended in the {@code JsonbException} of BUG-20261206-109, "nested too deeply". A codec that meets again the instance
 * it is writing, while it writes it, would do the same forever: {@link #enter} refuses it at once, naming the codec
 * and the class.
 *
 * <p>The calls are bound once per {@code toJson}, by {@link #CURRENT}: a nested codec call adds no stack frame of its
 * own, so a deep chain of instances written by a codec (a box holding a box) goes as deep as before. A codec run
 * outside a {@code toJson} of this implementation is not guarded. The same instance written twice one after the other,
 * or two instances along a chain, is no cycle: an instance is the codec's only while it writes it.</p>
 */
final class CodecCalls {

    /** The calls of the {@code toJson} running on this thread. */
    static final ScopedValue<CodecCalls> CURRENT = ScopedValue.newInstance();

    /** The thread of the {@code toJson}: a subtask forked inside a codec inherits the binding, not the calls. */
    private final Thread thread = Thread.currentThread();

    /** The calls running, made at the first one: most writes run no codec. */
    private Set<Call> running;

    /** A codec writing an instance, of the calls {@code calls}: equal by the identity of both. */
    private static final class Call {
        private final CodecCalls calls;
        private final Object codec;
        private final Object value;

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
     * @throws JsonbException when {@code codec} is writing {@code value} already: the value it handed back, or
     *                        returned, holds the instance it writes
     */
    static Object enter(Object codec, Class<?> codecClass, Object value) {
        if (!CURRENT.isBound()) return null;
        CodecCalls calls = CURRENT.get();
        if (calls.thread != Thread.currentThread()) return null;
        if (calls.running == null) calls.running = new HashSet<>();
        Call call = new Call(calls, codec, value);
        if (!calls.running.add(call)) {
            throw new JsonbException(codecClass.getName() + " hands back, or returns, a value that holds the instance of "
                    + value.getClass().getName() + " it is writing: the write would never end");
        }
        return call;
    }

    /** Ends what {@link #enter} recorded; nothing for {@code null}. */
    static void exit(Object entered) {
        if (entered instanceof Call call) call.calls.running.remove(call);
    }
}

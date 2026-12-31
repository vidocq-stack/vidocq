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
package io.vidocq.jakartaee.champollion.jsonb.spi;

import io.vidocq.jakartaee.champollion.jsonb.internal.CodecCalls;

/**
 * The guard a generated {@link JsonbBinding} puts around the adapters and serializers of its properties, the one the
 * runtime puts around its own (BUG-20261211-31): a codec that hands back, or returns, a value holding the instance it
 * writes meets that instance again at each level, and is refused with a {@code JsonbException} naming it after a few
 * levels, long before the stack overflows. A codec that meets the instance once again and stops there (one that breaks
 * a cycle of the graph by itself) is written as before.
 *
 * <p>The generated code calls {@link #enter} before the codec, and {@link #exit} in a {@code finally} once the value
 * the codec makes is written. Outside a {@code toJson} of this implementation, both do nothing.</p>
 */
public final class JsonbCodecCalls {

    private JsonbCodecCalls() {
    }

    /**
     * Records that {@code codec}, an instance of {@code codecClass} or what supplies it, writes {@code value}; returns
     * what {@link #exit} takes.
     *
     * @throws jakarta.json.bind.JsonbException when {@code codec} writes {@code value} a few times already, one call
     *                                          inside the other
     */
    public static Object enter(Object codec, Class<?> codecClass, Object value) {
        return CodecCalls.enter(codec, codecClass, value);
    }

    /** Ends what {@link #enter} recorded. */
    public static void exit(Object entered) {
        CodecCalls.exit(entered);
    }
}

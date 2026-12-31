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
package io.vidocq.microprofile.dirac.internal;

import org.eclipse.microprofile.metrics.Counter;

import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Internal implementation of a monotonic {@link Counter}, backed by a {@link LongAdder}.
 *
 * <p>A counter can also start from a count the JVM keeps, such as the collection count of a garbage collector
 * (base metric {@code gc.total}): its count is then that source plus what {@code inc} added, so it follows the
 * source and keeps the whole {@link Counter} contract.</p>
 */
final class CounterImpl implements Counter {
    private static final LongSupplier NO_SOURCE = () -> 0L;

    private final LongAdder value = new LongAdder();
    private final LongSupplier source;

    CounterImpl() {
        this(NO_SOURCE);
    }

    /** A counter whose count is read from {@code source}, a monotonic count such as an MXBean's. */
    CounterImpl(LongSupplier source) {
        this.source = Objects.requireNonNull(source, "source must not be null");
    }

    @Override
    public void inc() {
        value.increment();
    }

    @Override
    public void inc(long n) {
        if (n < 0) {
            throw new IllegalArgumentException("A counter can only be incremented by a non-negative value");
        }
        value.add(n);
    }

    @Override
    public long getCount() {
        return source.getAsLong() + value.sum();
    }
}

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
package io.vidocq.microprofile.heisenberg.internal;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Objects;

// Arrays copied on construction, compared, hashed and printed by content; the engines read them on every call
@SuppressWarnings("ArrayRecordComponent")
public record RetryConfig(
        int maxRetries,
        long delay,
        ChronoUnit delayUnit,
        long maxDuration,
        ChronoUnit durationUnit,
        long jitter,
        ChronoUnit jitterDelayUnit,
        Class<? extends Throwable>[] retryOn,
        Class<? extends Throwable>[] abortOn
) {
    public RetryConfig {
        // MP FT 4.1 §3.4: maxRetries = -1 means "retry indefinitely"
        // (infinite interpretation by RetryEngine). Any value < -1 is invalid.
        if (maxRetries < -1) {
            throw new IllegalArgumentException("@Retry maxRetries must be >= -1, got " + maxRetries);
        }
        if (delay < 0) {
            throw new IllegalArgumentException("@Retry delay must be >= 0, got " + delay);
        }
        if (maxDuration < 0) {
            throw new IllegalArgumentException("@Retry maxDuration must be >= 0, got " + maxDuration);
        }
        if (jitter < 0) {
            throw new IllegalArgumentException("@Retry jitter must be >= 0, got " + jitter);
        }
        retryOn = retryOn == null ? new Class[]{Exception.class} : retryOn.clone();
        abortOn = abortOn == null ? new Class[0] : abortOn.clone();
    }

    public Duration delayDuration() {
        return Duration.of(delay, delayUnit);
    }

    public Duration maxDurationValue() {
        return Duration.of(maxDuration, durationUnit);
    }

    public Duration jitterDuration() {
        return Duration.of(jitter, jitterDelayUnit);
    }

    /** Compares the exception-type arrays by content, as a value record should. */
    @Override
    public boolean equals(Object other) {
        return other instanceof RetryConfig(var otherMaxRetries, var otherDelay, var otherDelayUnit,
                var otherMaxDuration, var otherDurationUnit, var otherJitter, var otherJitterDelayUnit,
                var otherRetryOn, var otherAbortOn)
                && maxRetries == otherMaxRetries
                && delay == otherDelay
                && maxDuration == otherMaxDuration
                && jitter == otherJitter
                && delayUnit == otherDelayUnit
                && durationUnit == otherDurationUnit
                && jitterDelayUnit == otherJitterDelayUnit
                && Arrays.equals(retryOn, otherRetryOn)
                && Arrays.equals(abortOn, otherAbortOn);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(maxRetries, delay, delayUnit, maxDuration, durationUnit, jitter, jitterDelayUnit);
        result = 31 * result + Arrays.hashCode(retryOn);
        return 31 * result + Arrays.hashCode(abortOn);
    }

    @Override
    public String toString() {
        return "RetryConfig[maxRetries=" + maxRetries + ", delay=" + delay + ", delayUnit=" + delayUnit
                + ", maxDuration=" + maxDuration + ", durationUnit=" + durationUnit + ", jitter=" + jitter
                + ", jitterDelayUnit=" + jitterDelayUnit + ", retryOn=" + Arrays.toString(retryOn)
                + ", abortOn=" + Arrays.toString(abortOn) + "]";
    }
}

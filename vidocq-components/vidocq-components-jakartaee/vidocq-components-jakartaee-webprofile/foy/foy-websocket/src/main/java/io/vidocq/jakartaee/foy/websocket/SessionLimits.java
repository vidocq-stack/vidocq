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
package io.vidocq.jakartaee.foy.websocket;

import java.util.function.UnaryOperator;

/**
 * The bounds of the sessions of a container that the context parameters set.
 *
 * @param idleTimeout    the idle timeout of the sessions until the application sets its own, in milliseconds, kept
 *                       alive by pings (BUG-20261210-11); {@code 0} or less for none
 * @param maxQueuedSends the most asynchronous sends of a session that wait behind the one being written
 *                       (BUG-20261210-12); {@code 0} or less for no limit
 * @param maxQueuedBytes the most bytes (a character of text counting as one) those sends hold; {@code 0} or less for
 *                       no limit
 * @param maxTotalQueuedBytes the most bytes the waiting sends of all the sessions of the container hold together
 *                       (BUG-20261219-48); {@code 0} or less for no limit
 */
record SessionLimits(long idleTimeout, int maxQueuedSends, long maxQueuedBytes, long maxTotalQueuedBytes) {

    /** The context parameter of {@link #idleTimeout()}. */
    static final String IDLE_TIMEOUT_PARAMETER = "io.vidocq.foy.websocket.idle-timeout";
    /** The context parameter of {@link #maxQueuedSends()}. */
    static final String MAX_QUEUED_SENDS_PARAMETER = "io.vidocq.foy.websocket.max-queued-sends";
    /** The context parameter of {@link #maxQueuedBytes()}. */
    static final String MAX_QUEUED_BYTES_PARAMETER = "io.vidocq.foy.websocket.max-queued-bytes";
    /** The context parameter of {@link #maxTotalQueuedBytes()}. */
    static final String MAX_TOTAL_QUEUED_BYTES_PARAMETER = "io.vidocq.foy.websocket.max-total-queued-bytes";
    /** The default of {@link #maxTotalQueuedBytes()}: 256 MiB, the queues of sixteen sessions full to their bound. */
    private static final long DEFAULT_MAX_TOTAL_QUEUED_BYTES = 256L << 20;

    /** Two minutes, ten thousand sends and 16 MiB per session, 256 MiB for the container. */
    static final SessionLimits DEFAULTS = new SessionLimits(120_000, 10_000, 16L << 20);

    /** The limits of a session, with the default bound of the container. */
    SessionLimits(long idleTimeout, int maxQueuedSends, long maxQueuedBytes) {
        this(idleTimeout, maxQueuedSends, maxQueuedBytes, DEFAULT_MAX_TOTAL_QUEUED_BYTES);
    }

    /**
     * The limits {@code parameters} give by name, the default of each one absent.
     *
     * @throws IllegalArgumentException when one is not a whole number
     */
    static SessionLimits of(UnaryOperator<String> parameters) {
        return new SessionLimits(
                number(parameters, IDLE_TIMEOUT_PARAMETER, DEFAULTS.idleTimeout),
                Math.clamp(number(parameters, MAX_QUEUED_SENDS_PARAMETER, DEFAULTS.maxQueuedSends),
                        Integer.MIN_VALUE, Integer.MAX_VALUE),
                number(parameters, MAX_QUEUED_BYTES_PARAMETER, DEFAULTS.maxQueuedBytes),
                number(parameters, MAX_TOTAL_QUEUED_BYTES_PARAMETER, DEFAULTS.maxTotalQueuedBytes));
    }

    private static long number(UnaryOperator<String> parameters, String name, long absent) {
        String value = parameters.apply(name);
        if (value == null || value.isBlank()) {
            return absent;
        }
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("The context parameter " + name + " must be a whole number, not "
                    + OriginPolicy.printable(value), e);
        }
    }
}

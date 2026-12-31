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
package io.vidocq.transport.chappe.http.h2;

import java.nio.ByteBuffer;

/**
 * HTTP/2 settings (RFC 9113, Section 6.5).
 */
public record Http2Settings(
        int headerTableSize,
        boolean enablePush,
        int maxConcurrentStreams,
        int initialWindowSize,
        int maxFrameSize,
        int maxHeaderListSize) {

    // Setting identifiers (RFC 9113, Section 6.5.1)
    public static final int HEADER_TABLE_SIZE = 0x1;
    public static final int ENABLE_PUSH = 0x2;
    public static final int MAX_CONCURRENT_STREAMS = 0x3;
    public static final int INITIAL_WINDOW_SIZE = 0x4;
    public static final int MAX_FRAME_SIZE = 0x5;
    public static final int MAX_HEADER_LIST_SIZE = 0x6;

    public static final Http2Settings DEFAULT = new Http2Settings(4096, false, 100, 65535, 16384, 8192);

    /**
     * The settings a server advertises: {@link #DEFAULT}, with {@code maxHeaderListSize} as its
     * SETTINGS_MAX_HEADER_LIST_SIZE.
     */
    public static Http2Settings serverDefaults(int maxHeaderListSize) {
        return serverDefaults(maxHeaderListSize, DEFAULT.initialWindowSize);
    }

    /**
     * The settings a server advertises: {@link #DEFAULT}, with {@code maxHeaderListSize} as its
     * SETTINGS_MAX_HEADER_LIST_SIZE and {@code initialWindowSize} as its SETTINGS_INITIAL_WINDOW_SIZE, the receive
     * window of each stream (2^16-1 to 2^31-1, RFC 9113 §6.9.2: the caller checks the range).
     */
    public static Http2Settings serverDefaults(int maxHeaderListSize, int initialWindowSize) {
        return new Http2Settings(
                DEFAULT.headerTableSize,
                DEFAULT.enablePush,
                DEFAULT.maxConcurrentStreams,
                initialWindowSize,
                DEFAULT.maxFrameSize,
                maxHeaderListSize);
    }

    /** The smallest SETTINGS_MAX_FRAME_SIZE a peer may set, 2^14 (RFC 9113 §6.5.2). */
    public static final int MIN_MAX_FRAME_SIZE = 16_384;

    /** The largest SETTINGS_MAX_FRAME_SIZE a peer may set, 2^24-1 (RFC 9113 §6.5.2). */
    public static final int MAX_MAX_FRAME_SIZE = 0xFF_FFFF;

    /**
     * Parses a SETTINGS payload and returns the updated settings. A value out of the range RFC 9113
     * §6.5.2 gives its setting is a connection error (BUG-20261203-15): SETTINGS_ENABLE_PUSH other
     * than 0 or 1 and SETTINGS_MAX_FRAME_SIZE outside 2^14..2^24-1 are a PROTOCOL_ERROR,
     * SETTINGS_INITIAL_WINDOW_SIZE above 2^31-1 (negative as an {@code int}) a FLOW_CONTROL_ERROR.
     * The other values are 32-bit unsigned: one of 2^31 or more is negative here, and its user
     * reads it so (an unbounded HEADER_TABLE_SIZE, MAX_CONCURRENT_STREAMS or MAX_HEADER_LIST_SIZE).
     *
     * @throws Http2ConnectionException if a value is out of the range of its setting
     */
    public Http2Settings applyFrom(ByteBuffer payload, int length) throws Http2ConnectionException {
        int htSize = headerTableSize;
        boolean push = enablePush;
        int maxStreams = maxConcurrentStreams;
        int winSize = initialWindowSize;
        int maxFrame = maxFrameSize;
        int maxHeader = maxHeaderListSize;

        for (int i = 0; i < length; i += 6) {
            int id = payload.getShort() & 0xFFFF;
            int value = payload.getInt();
            switch (id) {
                case HEADER_TABLE_SIZE -> htSize = value;
                case ENABLE_PUSH -> push = checkEnablePush(value);
                case MAX_CONCURRENT_STREAMS -> maxStreams = value;
                case INITIAL_WINDOW_SIZE -> winSize = checkInitialWindowSize(value);
                case MAX_FRAME_SIZE -> maxFrame = checkMaxFrameSize(value);
                case MAX_HEADER_LIST_SIZE -> maxHeader = value;
                default -> {
                    // an unknown setting is ignored (RFC 9113 §6.5.2)
                }
            }
        }
        return new Http2Settings(htSize, push, maxStreams, winSize, maxFrame, maxHeader);
    }

    private static boolean checkEnablePush(int value) throws Http2ConnectionException {
        if (value != 0 && value != 1) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "SETTINGS_ENABLE_PUSH must be 0 or 1, got " + unsigned(value));
        }
        return value == 1;
    }

    private static int checkInitialWindowSize(int value) throws Http2ConnectionException {
        if (value < 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FLOW_CONTROL_ERROR, "SETTINGS_INITIAL_WINDOW_SIZE above 2^31-1: " + unsigned(value));
        }
        return value;
    }

    private static int checkMaxFrameSize(int value) throws Http2ConnectionException {
        if (value < MIN_MAX_FRAME_SIZE || value > MAX_MAX_FRAME_SIZE) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "SETTINGS_MAX_FRAME_SIZE out of 2^14..2^24-1: " + unsigned(value));
        }
        return value;
    }

    private static String unsigned(int value) {
        return Integer.toUnsignedString(value);
    }

    /** Encodes the server settings into a buffer. */
    public void writeTo(ByteBuffer buf) {
        putSetting(buf, MAX_CONCURRENT_STREAMS, maxConcurrentStreams);
        putSetting(buf, INITIAL_WINDOW_SIZE, initialWindowSize);
        putSetting(buf, MAX_FRAME_SIZE, maxFrameSize);
        putSetting(buf, MAX_HEADER_LIST_SIZE, maxHeaderListSize);
    }

    /** Number of bytes written by {@link #writeTo}. */
    public int wireSize() {
        return 4 * 6; // 4 settings x 6 bytes each
    }

    private static void putSetting(ByteBuffer buf, int id, int value) {
        buf.putShort((short) id);
        buf.putInt(value);
    }
}

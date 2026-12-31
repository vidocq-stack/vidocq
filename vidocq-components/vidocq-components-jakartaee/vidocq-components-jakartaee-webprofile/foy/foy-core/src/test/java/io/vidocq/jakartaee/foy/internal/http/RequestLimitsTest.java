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
package io.vidocq.jakartaee.foy.internal.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RequestLimitsTest {

    @Test
    void defaultsAreTheDocumentedOnes() {
        assertEquals(10L * 1024 * 1024, RequestLimits.DEFAULTS.maxChunkedRequestBodySize());
        assertEquals(2L * 1024 * 1024, RequestLimits.DEFAULTS.maxFormBodySize());
        assertEquals(50, RequestLimits.DEFAULTS.maxMultipartParts());
        assertEquals(8 * 1024, RequestLimits.DEFAULTS.maxMultipartPartHeaderSize());
    }

    @Test
    void minusOneLiftsACeilingAndAnythingLowerIsRefused() {
        var unlimited = RequestLimits.DEFAULTS.withMaxChunkedRequestBodySize(-1).withMaxFormBodySize(-1)
                .withMaxMultipartParts(-1);
        assertEquals(-1, unlimited.maxChunkedRequestBodySize());
        assertEquals(-1, unlimited.maxFormBodySize());
        assertEquals(-1, unlimited.maxMultipartParts());
        assertEquals(0, RequestLimits.DEFAULTS.withMaxFormBodySize(0).maxFormBodySize(), "0 accepts only an empty body");
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxChunkedRequestBodySize(-2));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxFormBodySize(-2));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxMultipartParts(0));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxMultipartPartHeaderSize(0));
    }

    @Test
    void theParameterCountIsBoundedByDefault() {
        assertEquals(1000, RequestLimits.DEFAULTS.maxParameterCount());
        assertEquals(-1, RequestLimits.DEFAULTS.withMaxParameterCount(-1).maxParameterCount());
        assertEquals(1, RequestLimits.DEFAULTS.withMaxParameterCount(1).maxParameterCount());
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxParameterCount(0));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxParameterCount(-2));
        var other = RequestLimits.DEFAULTS.withMaxParameterCount(7);
        assertEquals(7, other.withMaxFormBodySize(1).withMaxChunkedRequestBodySize(1).withMaxMultipartParts(1)
                .withMaxMultipartPartHeaderSize(1).maxParameterCount(), "the other withers keep it");
    }

    @Test
    void theFourLimitConstructorKeepsTheDefaultParameterCount() {
        assertEquals(RequestLimits.DEFAULTS, new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50, 8 * 1024));
    }

    /** BUG-20261206-110: the live HTTP sessions of an application are bounded by default. */
    @Test
    void theLiveSessionCountIsBoundedByDefault() {
        assertEquals(10_000, RequestLimits.DEFAULTS.maxActiveSessions());
        assertEquals(-1, RequestLimits.DEFAULTS.withMaxActiveSessions(-1).maxActiveSessions());
        assertEquals(1, RequestLimits.DEFAULTS.withMaxActiveSessions(1).maxActiveSessions());
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxActiveSessions(0));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxActiveSessions(-2));
        var other = RequestLimits.DEFAULTS.withMaxActiveSessions(7);
        assertEquals(7, other.withMaxFormBodySize(1).withMaxChunkedRequestBodySize(1).withMaxMultipartParts(1)
                .withMaxMultipartPartHeaderSize(1).withMaxParameterCount(1).maxActiveSessions(),
                "the other withers keep it");
        assertEquals(3, RequestLimits.DEFAULTS.withMaxParameterCount(3).withMaxActiveSessions(5).maxParameterCount());
    }

    @Test
    void theFiveLimitConstructorKeepsTheDefaultSessionCount() {
        assertEquals(RequestLimits.DEFAULTS,
                new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50, 8 * 1024, 1000));
    }

    /** BUG-20261214-16: the logged-in sessions of one caller are bounded by default. */
    @Test
    void theSessionsOfOneCallerAreBoundedByDefault() {
        assertEquals(10, RequestLimits.DEFAULTS.maxSessionsPerPrincipal());
        assertEquals(-1, RequestLimits.DEFAULTS.withMaxSessionsPerPrincipal(-1).maxSessionsPerPrincipal());
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxSessionsPerPrincipal(0));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxSessionsPerPrincipal(-2));
        var other = RequestLimits.DEFAULTS.withMaxSessionsPerPrincipal(3);
        assertEquals(3, other.withMaxFormBodySize(1).withMaxChunkedRequestBodySize(1).withMaxMultipartParts(1)
                .withMaxMultipartPartHeaderSize(1).withMaxParameterCount(1).withMaxActiveSessions(5)
                .maxSessionsPerPrincipal(), "the other withers keep it");
        assertEquals(RequestLimits.DEFAULTS,
                new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50, 8 * 1024, 1000, 10_000),
                "the six-limit constructor keeps the default bound");
    }

    /** BUG-20261219-46: the header lines of a multipart part are bounded by default. */
    @Test
    void theHeaderLinesOfAPartAreBoundedByDefault() {
        assertEquals(16, RequestLimits.DEFAULTS.maxMultipartPartHeaders());
        assertEquals(-1, RequestLimits.DEFAULTS.withMaxMultipartPartHeaders(-1).maxMultipartPartHeaders());
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxMultipartPartHeaders(0));
        assertThrows(IllegalArgumentException.class, () -> RequestLimits.DEFAULTS.withMaxMultipartPartHeaders(-2));
        var other = RequestLimits.DEFAULTS.withMaxMultipartPartHeaders(4);
        assertEquals(4, other.withMaxFormBodySize(1).withMaxChunkedRequestBodySize(1).withMaxMultipartParts(1)
                .withMaxMultipartPartHeaderSize(1).withMaxParameterCount(1).withMaxActiveSessions(5)
                .withMaxSessionsPerPrincipal(2).maxMultipartPartHeaders(), "the other withers keep it");
        assertEquals(RequestLimits.DEFAULTS,
                new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50, 8 * 1024, 1000, 10_000, 10),
                "the seven-limit constructor keeps the default bound");
    }
}

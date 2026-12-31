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
package io.vidocq.microprofile.humboldt.sdk.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/** What an application reads in its own log while its collector is down (BUG-20261205-65). */
class FailureLogTest {

    private static final Duration ONE_SECOND = Duration.ofSeconds(1);

    private final ManualClock clock = new ManualClock();
    private final RecordingLogger logger = new RecordingLogger();
    private final FailureLog log = new FailureLog(logger, clock);

    private void failEverySecond(int seconds) {
        for (int i = 0; i < seconds; i++) {
            log.failed(() -> "down");
            clock.advance(ONE_SECOND);
        }
    }

    @Test
    void the_first_failure_is_logged_at_once_then_one_a_minute() {
        failEverySecond(60);
        assertEquals(List.of("WARNING down"), logger.lines);

        failEverySecond(1);
        assertEquals(List.of("WARNING down", "WARNING down (59 other failures since the previous message)"),
                logger.lines);

        failEverySecond(59 + 58 * 60);
        assertEquals(60, logger.lines.size(), "an hour of failures, one a second");
    }

    @Test
    void the_recovery_is_logged_once() {
        failEverySecond(3);
        log.recovered(() -> "back");
        log.recovered(() -> "back");

        assertEquals(List.of("WARNING down", "INFO back"), logger.lines);
    }

    @Test
    void a_success_without_a_failure_says_nothing() {
        log.recovered(() -> fail("the message is not asked for"));

        assertEquals(List.of(), logger.lines);
    }

    @Test
    void a_collector_that_comes_and_goes_is_bounded_too() {
        for (int second = 0; second < 120; second++) {
            log.failed(() -> "down");
            log.recovered(() -> "back");
            clock.advance(ONE_SECOND);
        }

        assertEquals(List.of("WARNING down", "INFO back",
                "WARNING down (59 other failures since the previous message)", "INFO back"), logger.lines);
    }

    @Test
    void an_outage_that_starts_again_within_the_minute_is_logged_when_it_lasts() {
        log.failed(() -> "down");
        log.recovered(() -> "back");
        clock.advance(ONE_SECOND);
        failEverySecond(60);

        assertEquals(List.of("WARNING down", "INFO back",
                "WARNING down (59 other failures since the previous message)"), logger.lines);
    }

    @Test
    void the_messages_are_logged_under_the_export_context_with_their_cause() {
        IllegalStateException cause = new IllegalStateException("collector");
        log.failed(() -> "down", cause);
        log.recovered(() -> "back");

        assertEquals(List.of(true, true), logger.exporting);
        assertEquals(List.of(cause), logger.thrown);
    }
}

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

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mark of the code that exports: set for the call, on its thread, and taken back (BUG-20261205-65). */
class ExportContextTest {

    @Test
    void the_mark_lasts_as_long_as_the_call() {
        AtomicBoolean during = new AtomicBoolean();

        assertFalse(ExportContext.isExporting());
        ExportContext.run(() -> during.set(ExportContext.isExporting()));
        assertTrue(during.get());
        assertFalse(ExportContext.isExporting());

        assertTrue(ExportContext.call(ExportContext::isExporting));
        assertFalse(ExportContext.isExporting());
    }

    @Test
    void an_export_that_throws_leaves_no_mark() {
        IllegalStateException thrown = new IllegalStateException("collector");
        Runnable failing = () -> {
            throw thrown;
        };

        assertEquals(thrown, assertThrows(IllegalStateException.class, () -> ExportContext.run(failing)));
        assertFalse(ExportContext.isExporting());
    }

    @Test
    void wrap_carries_the_mark_to_the_thread_that_runs_the_task() {
        AtomicBoolean plain = new AtomicBoolean(true);
        AtomicBoolean wrapped = new AtomicBoolean();

        ExportContext.run(() -> {
            try {
                Thread.ofVirtual().start(() -> plain.set(ExportContext.isExporting())).join();
                Thread.ofVirtual().start(ExportContext.wrap(() -> wrapped.set(ExportContext.isExporting()))).join();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        assertFalse(plain.get(), "a context does not follow the work a thread hands to another one");
        assertTrue(wrapped.get());
    }
}

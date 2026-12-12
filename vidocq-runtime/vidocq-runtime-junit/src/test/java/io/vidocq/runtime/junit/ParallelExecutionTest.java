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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A run that executes test classes in parallel is told that @VidocqTest classes do not. */
class ParallelExecutionTest {

    private static final String KEY = "junit.jupiter.execution.parallel.enabled";

    @AfterEach
    void clear() {
        System.clearProperty(KEY);
    }

    @Test
    void parallelExecutionIsRequestedByTheSystemProperty() {
        System.setProperty(KEY, "true");

        assertTrue(VidocqTestSessionListener.parallelRequested(getClass().getClassLoader()));
    }

    @Test
    void parallelExecutionIsRequestedByJunitPlatformProperties(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        java.nio.file.Files.writeString(dir.resolve("junit-platform.properties"), KEY + "=true\n");
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] {dir.toUri().toURL()}, null)) {
            assertTrue(VidocqTestSessionListener.parallelRequested(loader));
        }
    }

    @Test
    void aLoaderWithoutPlatformPropertiesIsSequential() throws Exception {
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[0], null)) {
            assertFalse(VidocqTestSessionListener.parallelRequested(loader));
        }
        assertFalse(VidocqTestSessionListener.parallelRequested(null));
    }

    @Test
    void theSessionWarnsOfAParallelRun() {
        System.setProperty(KEY, "true");

        assertTrue(warningsOf(getClass().getClassLoader()).stream().anyMatch(PARALLEL_WARNING));
    }

    @Test
    void aSequentialRunIsNotWarnedOf() {
        assertTrue(warningsOf(getClass().getClassLoader()).stream().noneMatch(PARALLEL_WARNING));
    }

    private static final java.util.function.Predicate<java.util.logging.LogRecord> PARALLEL_WARNING =
            entry -> java.util.logging.Level.WARNING.equals(entry.getLevel());

    private static java.util.List<java.util.logging.LogRecord> warningsOf(ClassLoader loader) {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(VidocqTestSessionListener.class.getName());
        java.util.List<java.util.logging.LogRecord> entries = new java.util.ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord entry) {
                entries.add(entry);
            }

            @Override
            public void flush() {
                // nothing to flush
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        logger.addHandler(handler);
        try {
            VidocqTestSessionListener.warnIfParallel(loader);
        } finally {
            logger.removeHandler(handler);
        }
        return entries;
    }

    @Test
    void withoutTheKeyTheRunIsSequential() {
        assertFalse(VidocqTestSessionListener.parallelRequested(getClass().getClassLoader()));
    }
}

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

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;

import java.util.function.Supplier;

/**
 * Marks the code that exports telemetry, in the OpenTelemetry {@link Context} of its thread.
 *
 * <p>The logs SDK drops every record emitted under that mark: a record the export itself produces would start the
 * next export, which would produce another one, without end (BUG-20261205-65). OpenTelemetry marks its exporters the
 * same way ({@code InstrumentationUtil.suppressInstrumentation}).</p>
 *
 * <p>A context does not follow the work a thread hands to another one. An exporter that exports on threads of its own
 * carries the mark there with {@link #wrap(Runnable)}.</p>
 */
public final class ExportContext {

    private static final ContextKey<Boolean> EXPORTING = ContextKey.named("humboldt-exporting");

    private ExportContext() {}

    /** Whether the current thread is exporting telemetry. */
    public static boolean isExporting() {
        return Context.current().get(EXPORTING) != null;
    }

    /** Runs {@code export} under the mark. */
    public static void run(Runnable export) {
        exporting().wrap(export).run();
    }

    /** Runs {@code export} under the mark and returns its result. */
    public static <T> T call(Supplier<T> export) {
        return exporting().wrapSupplier(export).get();
    }

    /** {@code export}, run under the mark on whatever thread runs it. */
    public static Runnable wrap(Runnable export) {
        return () -> run(export);
    }

    private static Context exporting() {
        return Context.current().with(EXPORTING, Boolean.TRUE);
    }
}

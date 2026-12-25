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
package io.vidocq.buildinfo;

import java.io.PrintWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.spi.ToolProvider;

/**
 * Stands for the writer of the inventory of vidocq-runtime-tooling, which this plugin cannot depend on, not even in
 * its tests: every module of the runtime is built with this plugin. Registered in the test's
 * {@code META-INF/services}, under the same name.
 */
public final class RecordingInventoryTool implements ToolProvider {

    /** The arguments of each run, in order. */
    static final List<List<String>> calls = new CopyOnWriteArrayList<>();

    /** The arguments of each run so far, in order. */
    static List<List<String>> recorded() {
        return List.copyOf(calls);
    }

    /** What the next runs answer. */
    static volatile int exitCode;

    @Override
    public String name() {
        return ApiInventoryMojo.TOOL;
    }

    @Override
    public int run(PrintWriter out, PrintWriter err, String... args) {
        calls.add(List.of(args));
        if (exitCode != 0) {
            err.println("a description is wrong");
        }
        return exitCode;
    }
}

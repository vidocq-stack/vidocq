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
package io.vidocq.runtime.tooling;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.spi.ToolProvider;

/**
 * The {@link ApiInventory} as a {@link ToolProvider}, named {@value #TOOL_NAME}: what the build runs to write
 * {@code api-inventory.txt}. {@code vidocq-build-info-maven-plugin} finds it by that name in its own class path,
 * where the build root adds this jar as a plugin dependency; the plugin cannot depend on it, because every module of
 * the runtime, this one too, is built with that plugin.
 *
 * <pre>
 * vidocq-api-inventory --output &lt;file&gt; [--keys &lt;jar or directory&gt;]... [--plugin &lt;jar, directory or plugin.xml&gt;]...
 * </pre>
 *
 * <p>Exit code 0 when the file is written, 1 when a description or a descriptor cannot be read (each problem on the
 * error stream, and no file written: an inventory with a gap would freeze less than it says), 2 on a wrong command
 * line.
 */
public final class ApiInventoryTool implements ToolProvider {

    /** The name the tool is found by. */
    public static final String TOOL_NAME = "vidocq-api-inventory";

    private static final String USAGE = "usage: " + TOOL_NAME
            + " --output <file> [--keys <jar or directory>]... [--plugin <jar, directory or plugin.xml>]...";

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public int run(PrintWriter out, PrintWriter err, String... args) {
        List<Path> outputs = new ArrayList<>();
        List<Path> keys = new ArrayList<>();
        List<Path> plugins = new ArrayList<>();
        for (int i = 0; i < args.length; i += 2) {
            String option = args[i];
            if (i + 1 == args.length) {
                err.println(TOOL_NAME + ": " + option + " takes a value");
                err.println(USAGE);
                return 2;
            }
            Path value = Path.of(args[i + 1]);
            switch (option) {
                case "--output" -> outputs.add(value);
                case "--keys" -> keys.add(value);
                case "--plugin" -> plugins.add(value);
                default -> {
                    err.println(TOOL_NAME + ": unknown option " + option);
                    err.println(USAGE);
                    return 2;
                }
            }
        }
        if (outputs.size() != 1) {
            err.println(TOOL_NAME + ": --output is required, once");
            err.println(USAGE);
            return 2;
        }
        Path output = outputs.getFirst();
        ApiInventory inventory = ApiInventory.of(keys, plugins);
        if (!inventory.problems().isEmpty()) {
            inventory.problems().forEach(problem -> err.println(TOOL_NAME + ": " + problem));
            return 1;
        }
        try {
            Path parent = output.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(output, inventory.text(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println(TOOL_NAME + ": cannot write " + output + ": " + e.getMessage());
            return 1;
        }
        out.println(TOOL_NAME + ": " + (inventory.lines().size() - 1) + " facts written to " + output);
        return 0;
    }
}

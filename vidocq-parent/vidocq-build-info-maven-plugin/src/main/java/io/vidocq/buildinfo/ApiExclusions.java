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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * The reviewed exclusion file of a module, {@code japicmp-excludes.txt} (Vidocq/vidocq#288): the incompatible changes
 * the 1.x promise lets through, one per line,
 * {@code element | reason | date}, where the element is what japicmp's {@code <exclude>} reads (a class, a
 * {@code Class#member}, a package ending in {@code .*}) and the date is {@code yyyy-MM-dd}. A line starting with
 * {@code #} and a blank line are comments. The file is read in review, so a line without a reason or a date, a
 * wildcard over a whole component and an annotation filter are refused.
 */
final class ApiExclusions {

    static final String FILE_NAME = "japicmp-excludes.txt";
    private static final int FIELDS = 3;
    private static final int MIN_WILDCARD_SEGMENTS = 3;

    /** One element let through, why, and when it was agreed. */
    record Entry(String element, String reason, LocalDate date) {
    }

    private ApiExclusions() {
    }

    /** The entries of the file; none when it does not exist. @throws IllegalArgumentException on a line it refuses. */
    static List<Entry> read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<String> lines = Files.readAllLines(file);
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            entries.add(entry(file.getFileName() + ":" + (i + 1), line));
        }
        return List.copyOf(entries);
    }

    private static Entry entry(String where, String line) {
        String[] fields = line.split("\\|", -1);
        if (fields.length != FIELDS) {
            throw new IllegalArgumentException(where + ": expected 'element | reason | date (yyyy-MM-dd)', found: " + line);
        }
        String element = fields[0].strip();
        String reason = fields[1].strip();
        String date = fields[2].strip();
        if (element.isEmpty()) {
            throw new IllegalArgumentException(where + ": the element is empty");
        }
        if (reason.isEmpty()) {
            throw new IllegalArgumentException(where + ": " + element + " has no reason; say why it is let through");
        }
        if (isBlanket(element)) {
            throw new IllegalArgumentException(where + ": '" + element
                    + "' is a blanket exclusion; name the class or the member, or a package of its own component");
        }
        try {
            return new Entry(element, reason, LocalDate.parse(date));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(where + ": " + element + " has no date yyyy-MM-dd, found '" + date + "'", e);
        }
    }

    private static boolean isBlanket(String element) {
        if (element.startsWith("@") || element.startsWith("*")) {
            return true;
        }
        return element.endsWith(".*") && element.split("\\.").length - 1 < MIN_WILDCARD_SEGMENTS;
    }
}

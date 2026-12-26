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

import java.util.Comparator;
import java.util.List;

/**
 * What the migration analysis of a project found (Vidocq/vidocq#1402): what moves as it is, what changes shape, what
 * has no equivalent yet, what could not be read, and what no rule of the table covers. It is read only data, and
 * {@link #toText()} is its layout for a terminal.
 *
 * @param source              the source runtime whose table was used
 * @param detected            whether the source was found in the project, or given by the caller
 * @param findings            what matched a rule, sorted by file then line
 * @param notes               what the analysis could not read, with the reason, sorted by file then line
 * @param unknownDependencies the coordinates, distinct and sorted, that no rule covers
 * @param unknownKeys         the configuration keys, distinct and sorted, that no rule covers
 * @param filesRead           the files whose content was read
 * @param filesSkipped        the files that were not read: too large, not text, a link, unreadable
 */
public record MigrationReport(String source, boolean detected, List<MigrationFinding> findings, List<Note> notes,
        List<String> unknownDependencies, List<String> unknownKeys, int filesRead, int filesSkipped) {

    /** At most this many entries of a list of unknown things are printed by {@link #toText()}. */
    static final int TEXT_LIST_LIMIT = 20;
    /** At most this many notes are printed by {@link #toText()}. */
    static final int TEXT_NOTE_LIMIT = 200;

    private static final Comparator<MigrationFinding> FINDING_ORDER = Comparator
            .comparing(MigrationFinding::file).thenComparingInt(MigrationFinding::line)
            .thenComparing(MigrationFinding::what).thenComparing(MigrationFinding::status);
    private static final Comparator<Note> NOTE_ORDER = Comparator.comparing(Note::file).thenComparingInt(Note::line)
            .thenComparing(Note::message);

    /**
     * Something the analysis could not read, and why: a construct of a YAML file, a pom that is not XML, a file that
     * is too large. {@code line} is 0 for a whole file.
     */
    public record Note(String file, int line, String message) {}

    /**
     * The counts of a report. {@code notRead} counts the notes, {@code unknown} the dependencies and keys no rule
     * covers.
     */
    public record Summary(int same, int change, int noneYet, int notRead, int filesRead, int filesSkipped,
            int unknown) {}

    public MigrationReport {
        findings = findings.stream().sorted(FINDING_ORDER).toList();
        notes = notes.stream().sorted(NOTE_ORDER).toList();
        unknownDependencies = unknownDependencies.stream().distinct().sorted().toList();
        unknownKeys = unknownKeys.stream().distinct().sorted().toList();
    }

    /** The counts of this report. */
    public Summary summary() {
        return new Summary(count(MigrationStatus.SAME), count(MigrationStatus.CHANGE), count(MigrationStatus.NONE_YET),
                notes.size(), filesRead, filesSkipped, unknownDependencies.size() + unknownKeys.size());
    }

    private int count(MigrationStatus status) {
        return (int) findings.stream().filter(f -> f.status() == status).count();
    }

    /**
     * The report as text, with a layout that does not change from one run to the next: a header, then the blockers
     * ({@code NONE_YET}), the changes and the same, one finding per line,
     * {@code <file>:<line>  <STATUS>  <what> -> <counterpart>  (<see>)}, then what could not be read, what no rule
     * covers (at most {@value #TEXT_LIST_LIMIT} of each), and the summary. Paths are relative to the project, with
     * forward slashes; a line of 0 is a whole file.
     */
    public String toText() {
        StringBuilder text = new StringBuilder();
        text.append("Migration analysis: ").append(source).append(detected ? " (detected)" : " (given)").append('\n');
        section(text, "Blockers: NONE_YET", MigrationStatus.NONE_YET);
        section(text, "Changes: CHANGE", MigrationStatus.CHANGE);
        section(text, "Same: SAME", MigrationStatus.SAME);
        heading(text, "Not read", notes.size());
        notes.stream().limit(TEXT_NOTE_LIMIT).forEach(n -> text.append(n.file()).append(':').append(n.line())
                .append("  ").append(n.message()).append('\n'));
        more(text, notes.size(), TEXT_NOTE_LIMIT);
        list(text, "Not in the table: dependencies", unknownDependencies);
        list(text, "Not in the table: configuration keys", unknownKeys);
        Summary summary = summary();
        text.append('\n').append("Summary: ").append(summary.noneYet()).append(" blockers, ").append(summary.change())
                .append(" changes, ").append(summary.same()).append(" same, ").append(summary.notRead())
                .append(" not read, ").append(summary.unknown()).append(" not in the table; ")
                .append(summary.filesRead()).append(" files read, ").append(summary.filesSkipped())
                .append(" skipped\n");
        return text.toString();
    }

    private void section(StringBuilder text, String title, MigrationStatus status) {
        List<MigrationFinding> selected = findings.stream().filter(f -> f.status() == status).toList();
        heading(text, title, selected.size());
        for (MigrationFinding f : selected) {
            text.append(f.file()).append(':').append(f.line()).append("  ").append(f.status().name()).append("  ")
                    .append(f.what()).append(" -> ").append(f.counterpart()).append("  (").append(f.see())
                    .append(")\n");
        }
    }

    private static void list(StringBuilder text, String title, List<String> entries) {
        heading(text, title, entries.size());
        entries.stream().limit(TEXT_LIST_LIMIT).forEach(e -> text.append(e).append('\n'));
        more(text, entries.size(), TEXT_LIST_LIMIT);
    }

    private static void heading(StringBuilder text, String title, int count) {
        text.append('\n').append("== ").append(title).append(" (").append(count).append(")\n");
    }

    private static void more(StringBuilder text, int size, int limit) {
        if (size > limit) {
            text.append("... and ").append(size - limit).append(" more\n");
        }
    }
}

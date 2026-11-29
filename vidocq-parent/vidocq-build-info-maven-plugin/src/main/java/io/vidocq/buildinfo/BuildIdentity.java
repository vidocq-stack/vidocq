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

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The identity of a build, what {@code META-INF/vidocq/build-info/<artifactId>.properties} holds and the runtime's
 * {@code BuildInfo} reads: {@code vidocq:build-info} writes every key for an application (Vidocq/vidocq#380), and
 * {@code vidocq-build-info:build-info} the keys {@code git-commit-id-maven-plugin} wrote for the jars of
 * {@code io.vidocq:vidocq-parent}, without the full commit and the branch (Vidocq/vidocq#713).
 *
 * <p>Outside any git repository the build does not fail: the commit and the branch read {@value #UNVERSIONED}, and
 * the build time is still written. Without an answer from the {@code git} command, the dirty flag and the commit time
 * are left out (BUG-20261117-06).</p>
 *
 * @param version     the project version
 * @param commit      the full commit hash, or {@value #UNVERSIONED}
 * @param branch      the branch, {@code HEAD} when detached, or {@value #UNVERSIONED}
 * @param dirty       whether tracked files were modified, {@code null} when git could not tell
 * @param committedAt when the commit was made, {@code null} when git could not tell
 * @param builtAt     the build time, to the second
 */
public record BuildIdentity(String version, String commit, String branch, Boolean dirty, Instant committedAt,
                            Instant builtAt) {

    /** The commit of a build no repository names; the same word the runtime shows for a version it cannot find. */
    public static final String UNVERSIONED = "unversionned";

    /** The length of {@code git.commit.id.abbrev}, as {@code io.vidocq:vidocq-parent} sets it for its jars. */
    static final int ABBREVIATION = 8;

    /** What {@code git rev-parse --abbrev-ref HEAD} prints for a detached HEAD. */
    private static final String DETACHED = "HEAD";

    /**
     * The identity of a build of the project in {@code dir}, built at {@code builtAt}: {@code status} tells dirty, and
     * {@code commitTime} when the commit was made. Neither is asked outside a repository.
     */
    public static BuildIdentity collect(Path dir, String version, Instant builtAt, GitStatus status,
                                        GitCommitTime commitTime) {
        Optional<GitHead> head = GitHead.read(dir);
        if (head.isEmpty()) {
            return new BuildIdentity(version, UNVERSIONED, UNVERSIONED, null, null, builtAt);
        }
        String commit = head.get().commit();
        String branch = head.get().branch() == null ? DETACHED : head.get().branch();
        return new BuildIdentity(version, commit, branch, status.dirty(dir).orElse(null),
                commitTime.of(dir, commit).orElse(null), builtAt);
    }

    /**
     * Maven 3.10's default {@code project.build.outputTimestamp}, the oldest date a zip entry can carry: a pom that
     * sets none gets it, so it is no build time (BUG-20261107-01).
     */
    static final Instant MAVEN_PLACEHOLDER = Instant.parse("1980-02-01T00:00:00Z");

    /**
     * The build time: {@code project.build.outputTimestamp} when the pom sets one after {@link #MAVEN_PLACEHOLDER}, as
     * an ISO-8601 date-time or epoch seconds, so that a reproducible build stays reproducible; otherwise now, to the
     * second.
     */
    public static Instant buildTime(String outputTimestamp, Clock clock) {
        Instant chosen = parse(outputTimestamp);
        if (chosen != null && chosen.isAfter(MAVEN_PLACEHOLDER)) {
            return chosen;
        }
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant parse(String outputTimestamp) {
        if (outputTimestamp == null || outputTimestamp.isBlank()) {
            return null;
        }
        String value = outputTimestamp.strip();
        try {
            return OffsetDateTime.parse(value).toInstant().truncatedTo(ChronoUnit.SECONDS);
        } catch (DateTimeParseException _) {
            return value.matches("\\d{1,18}") ? Instant.ofEpochSecond(Long.parseLong(value)) : null;
        }
    }

    /** Whether no repository names this build. */
    public boolean isUnversioned() {
        return UNVERSIONED.equals(commit);
    }

    /** The first {@value #ABBREVIATION} characters of the commit, or {@value #UNVERSIONED}. */
    public String abbreviatedCommit() {
        return isUnversioned() || commit.length() <= ABBREVIATION ? commit : commit.substring(0, ABBREVIATION);
    }

    /**
     * The content of the properties file: sorted keys, no comment line, so that two builds of the same commit at the
     * same time write the same bytes. {@code git.commit.time} and {@code git.dirty} are left out when git could not
     * tell.
     */
    public String properties() {
        return properties(key -> true);
    }

    /** The content of the properties file, as {@link #properties()} writes it, with the keys {@code kept} alone. */
    public String properties(Predicate<String> kept) {
        StringBuilder out = new StringBuilder();
        for (String[] entry : entries()) {
            if (kept.test(entry[0])) {
                line(out, entry[0], entry[1]);
            }
        }
        return out.toString();
    }

    /** Every key and its value, sorted by key; {@code git.commit.time} and {@code git.dirty} when git could tell. */
    private List<String[]> entries() {
        List<String[]> entries = new ArrayList<>();
        entries.add(new String[] {"git.branch", branch});
        entries.add(new String[] {"git.build.time", instant(builtAt)});
        entries.add(new String[] {"git.build.version", version});
        entries.add(new String[] {"git.commit.id.abbrev", abbreviatedCommit()});
        entries.add(new String[] {"git.commit.id.full", commit});
        if (committedAt != null) {
            entries.add(new String[] {"git.commit.time", instant(committedAt)});
        }
        if (dirty != null) {
            entries.add(new String[] {"git.dirty", dirty.toString()});
        }
        return entries;
    }

    /**
     * What the log of a build says: {@code 9beafc47 on main, dirty, built 2026-11-07T17:36:03Z}, or
     * {@code unversionned (no git repository), built …}; what the {@code git} command did not tell is named:
     * {@code …, without the commit time: the git command did not answer}.
     */
    public String summary() {
        return summary(true);
    }

    /** {@link #summary()}, where the dirty flag is named as missing only when it was {@code asked} for. */
    public String summary(boolean dirtyAsked) {
        if (isUnversioned()) {
            return UNVERSIONED + " (no git repository), built " + builtAt;
        }
        StringBuilder text = new StringBuilder(abbreviatedCommit()).append(" on ").append(branch);
        if (dirty != null) {
            text.append(Boolean.TRUE.equals(dirty) ? ", dirty" : ", clean");
        }
        text.append(", built ").append(builtAt);
        List<String> untold = new ArrayList<>();
        if (dirty == null && dirtyAsked) {
            untold.add("the dirty flag");
        }
        if (committedAt == null) {
            untold.add("the commit time");
        }
        if (!untold.isEmpty()) {
            text.append(", without ").append(String.join(" and ", untold)).append(": the git command did not answer");
        }
        return text.toString();
    }

    /** An instant as both keys of a time read it, to the second: {@code 2026-11-07T17:36:03Z}. */
    private static String instant(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.SECONDS));
    }

    /** One {@code key=value} line, the value escaped as {@code java.util.Properties} reads it (ISO-8859-1). */
    private static void line(StringBuilder out, String key, String value) {
        out.append(key).append('=');
        for (int i = 0; i < value.length(); i++) {
            appendEscaped(out, value.charAt(i));
        }
        out.append('\n');
    }

    /** Backslash, line breaks and tabs escaped; a character outside printable ASCII as {@code \\uXXXX}. */
    private static void appendEscaped(StringBuilder out, char c) {
        switch (c) {
            case '\\' -> out.append("\\\\");
            case '\n' -> out.append("\\n");
            case '\r' -> out.append("\\r");
            case '\t' -> out.append("\\t");
            default -> {
                if (c < 0x20 || c > 0x7e) {
                    out.append(String.format("\\u%04x", (int) c));
                } else {
                    out.append(c);
                }
            }
        }
    }
}

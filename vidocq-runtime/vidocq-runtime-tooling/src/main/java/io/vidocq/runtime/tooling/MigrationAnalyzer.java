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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reads a project that comes from another runtime and says what moves to Vidocq, with the file and the line
 * (Vidocq/vidocq#1402). The sources are Spring Boot, Quarkus and Jakarta EE servers: Open Liberty, GlassFish and
 * WildFly, or a server in general ({@link MigrationTable#sources()}).
 *
 * <p>It is read only and works from the sources, so it works before a build: it reads the {@code pom.xml} files
 * (parent, dependencies, dependency management, plugins), the {@code .java} files of {@code src/main/java} and
 * {@code src/test/java} (imports and annotations, by a lexical scan), the configuration files
 * ({@code application*.properties}, {@code microprofile-config.properties}, {@code application*.yml} and
 * {@code .yaml}, whose nested keys are read as properties keys), and matches the name of every other file against the
 * descriptor rows of the table ({@code server.xml}, {@code jboss-web.xml}, ...) without opening it. A Gradle build is
 * reported as an unsupported file, not read. It changes nothing in the project.</p>
 *
 * <p>Each thing found is matched with the most specific rule of the source's {@link MigrationTable}
 * ({@link MigrationMatcher}) and becomes a {@link MigrationFinding}. A dependency or a configuration key that no rule
 * covers is not a finding: it is listed apart, and counted, in the {@link MigrationReport}. An import or an
 * annotation that no rule covers is not counted, since a source holds far too many of them.</p>
 */
public final class MigrationAnalyzer {

    private static final String SPRING_BOOT = "spring-boot";
    private static final String QUARKUS = "quarkus";
    private static final String SHARED_SERVER = "jakarta-ee-server";
    private static final String OPEN_LIBERTY = "open-liberty";
    private static final String GLASSFISH = "glassfish";
    private static final String WILDFLY = "wildfly";
    private static final String CHOICE = "pass the source explicitly, one of: " + String.join(", ",
            MigrationTable.sources());

    private MigrationAnalyzer() {}

    /**
     * The source runtime a project comes from, found in its poms (Spring Boot or Quarkus coordinates, a server's
     * plugin), its server descriptors ({@code server.xml}, {@code standalone.xml}, {@code glassfish-web.xml}, ...),
     * provided Jakarta EE APIs, and, for a build that is not read, its imports.
     *
     * @throws IllegalArgumentException when {@code projectDirectory} is not a directory, when nothing says which
     *                                  runtime it is, or when it says several; the message names the sources to pass
     */
    public static String detect(Path projectDirectory) {
        return detect(MigrationScan.read(projectDirectory));
    }

    /**
     * Analyses the project in {@code projectDirectory}.
     *
     * @param source one of {@link MigrationTable#sources()}, or {@code null} to find it in the project
     * @throws IllegalArgumentException when the directory is not one, the source is unknown, or the source is
     *                                  {@code null} and cannot be found
     */
    public static MigrationReport analyze(Path projectDirectory, String source) {
        MigrationTable.of(source == null ? SPRING_BOOT : source);
        MigrationScan scan = MigrationScan.read(projectDirectory);
        String chosen = source == null ? detect(scan) : source;
        return new Analysis(scan, new MigrationMatcher(MigrationTable.of(chosen))).report(chosen, source == null);
    }

    // --- detection

    private static String detect(MigrationScan scan) {
        Set<String> candidates = new TreeSet<>();
        boolean jakartaApi = false;
        for (MigrationScan.Pom pom : scan.poms()) {
            for (PomCoordinates.Coordinate c : pom.result().coordinates()) {
                coordinateSource(c).ifPresent(candidates::add);
                jakartaApi |= "provided".equals(c.scope()) && (c.groupId().startsWith("jakarta.")
                        || c.groupId().equals("javax") || c.groupId().startsWith("javax."));
            }
        }
        for (String file : scan.files()) {
            descriptorSource(file.substring(file.lastIndexOf('/') + 1)).ifPresent(candidates::add);
        }
        if (candidates.isEmpty() && jakartaApi) {
            return SHARED_SERVER;
        }
        if (candidates.isEmpty()) {
            candidates.addAll(importSources(scan));
        }
        if (candidates.size() == 1) {
            return candidates.iterator().next();
        }
        throw new IllegalArgumentException(candidates.isEmpty()
                ? "cannot tell which runtime the project comes from; " + CHOICE
                : "ambiguous: the project looks like " + String.join(" and ", candidates) + "; " + CHOICE);
    }

    private static Optional<String> coordinateSource(PomCoordinates.Coordinate c) {
        String group = c.groupId();
        if (group.startsWith("org.springframework.boot")) {
            return Optional.of(SPRING_BOOT);
        }
        if (group.startsWith("io.quarkus")) {
            return Optional.of(QUARKUS);
        }
        if (group.startsWith("io.openliberty")) {
            return Optional.of(OPEN_LIBERTY);
        }
        if (group.startsWith("org.wildfly")) {
            return Optional.of(WILDFLY);
        }
        return group.startsWith("org.glassfish.main") ? Optional.of(GLASSFISH) : Optional.empty();
    }

    private static Optional<String> descriptorSource(String name) {
        return switch (name) {
            case "server.xml" -> Optional.of(OPEN_LIBERTY);
            case "standalone.xml", "jboss-web.xml", "jboss-deployment-structure.xml", "jboss-ejb3.xml" ->
                    Optional.of(WILDFLY);
            default -> name.startsWith("glassfish-") && name.endsWith(".xml") ? Optional.of(GLASSFISH)
                    : Optional.empty();
        };
    }

    /** The weakest signal: what the sources import, for a project whose build is not a pom. */
    private static Set<String> importSources(MigrationScan scan) {
        Set<String> found = new TreeSet<>();
        for (MigrationScan.Source source : scan.sources()) {
            for (JavaUses.Import i : source.uses().imports()) {
                if (i.name().startsWith("org.springframework.")) {
                    found.add(SPRING_BOOT);
                } else if (i.name().startsWith("io.quarkus.")) {
                    found.add(QUARKUS);
                }
            }
        }
        return found;
    }

    // --- matching

    /** The matching of what a scan found with the rules of one source. */
    private static final class Analysis {
        private final MigrationScan scan;
        private final MigrationMatcher matcher;
        private final Set<MigrationFinding> findings = new LinkedHashSet<>();
        private final List<String> unknownDependencies = new ArrayList<>();
        private final List<String> unknownKeys = new ArrayList<>();
        private final List<MigrationReport.Note> notes = new ArrayList<>();

        Analysis(MigrationScan scan, MigrationMatcher matcher) {
            this.scan = scan;
            this.matcher = matcher;
        }

        MigrationReport report(String source, boolean detected) {
            notes.addAll(scan.notes());
            scan.poms().forEach(this::pom);
            scan.sources().forEach(this::source);
            scan.configs().forEach(this::config);
            files();
            return new MigrationReport(source, detected, List.copyOf(findings), notes, unknownDependencies,
                    unknownKeys, scan.filesRead(), scan.filesSkipped());
        }

        private void add(String file, int line, MigrationKind kind, String what, MigrationRule rule) {
            findings.add(new MigrationFinding(file, line, kind, rule.status(), what, rule.vidocq(), rule.see()));
        }

        private void pom(MigrationScan.Pom pom) {
            for (PomCoordinates.Coordinate c : pom.result().coordinates()) {
                Optional<MigrationRule> rule = matcher.dependency(c.groupId(), c.artifactId());
                if (rule.isPresent()) {
                    add(pom.file(), c.line(), MigrationKind.DEPENDENCY,
                            c.role() + ' ' + c.groupId() + ':' + c.artifactId(), rule.get());
                } else {
                    unknownDependencies.add(c.groupId() + ':' + c.artifactId());
                }
            }
            if (pom.result().problem() != null) {
                notes.add(new MigrationReport.Note(pom.file(), pom.result().problemLine(),
                        "cannot be read: " + pom.result().problem()));
            }
        }

        private void source(MigrationScan.Source source) {
            JavaUses.Result uses = source.uses();
            for (JavaUses.Import i : uses.imports()) {
                String name = i.wildcard() ? i.name() + ".*" : i.name();
                matcher.importOf(i.name()).ifPresent(rule -> add(source.file(), i.line(), MigrationKind.IMPORT,
                        "import " + name, rule));
            }
            for (JavaUses.Annotation a : uses.annotations()) {
                for (String candidate : uses.candidates(a.name())) {
                    Optional<MigrationRule> rule = matcher.annotation(candidate);
                    if (rule.isPresent()) {
                        add(source.file(), a.line(), MigrationKind.ANNOTATION, "annotation @" + candidate, rule.get());
                        break;
                    }
                }
            }
        }

        private void config(MigrationScan.Config config) {
            for (PropertyKeys.Key key : config.keys()) {
                Optional<MigrationRule> rule = matcher.config(key.key());
                if (rule.isPresent()) {
                    add(config.file(), key.line(), MigrationKind.CONFIG, "key " + key.key(), rule.get());
                } else {
                    unknownKeys.add(key.key());
                }
            }
            Optional<MigrationMatcher.FileMatch> file = matcher.file(config.file());
            for (int i = 0; i < config.documentLines().size() && file.isPresent(); i++) {
                MigrationRule rule = file.get().rule();
                findings.add(new MigrationFinding(config.file(), config.documentLines().get(i), MigrationKind.FILE,
                        rule.status(), "YAML document " + (i + 2),
                        "a `%<profile>.` prefix on each key of this document, in `vidocq.properties`", rule.see()));
            }
        }

        /** The file rules: a file by its name, and a folder rule once for the folder, with how many files it holds. */
        private void files() {
            Map<String, Integer> folders = new LinkedHashMap<>();
            Map<String, MigrationRule> folderRules = new LinkedHashMap<>();
            for (String path : scan.files()) {
                Optional<MigrationMatcher.FileMatch> match = matcher.file(path);
                if (match.isEmpty()) {
                    continue;
                }
                MigrationRule rule = match.get().rule();
                if (rule.match().endsWith("/**")) {
                    String[] segments = path.split("/");
                    int depth = match.get().matchedFrom() + rule.match().split("/").length - 1;
                    String folder = String.join("/", Arrays.copyOfRange(segments, 0, depth));
                    folders.merge(folder, 1, Integer::sum);
                    folderRules.putIfAbsent(folder, rule);
                } else {
                    add(path, 0, MigrationKind.FILE, "file " + path.substring(path.lastIndexOf('/') + 1), rule);
                }
            }
            folders.forEach((folder, count) -> add(folder, 0, MigrationKind.FILE,
                    "files under " + folder + " (" + count + (count == 1 ? " file)" : " files)"),
                    folderRules.get(folder)));
        }
    }
}

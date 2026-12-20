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
package io.vidocq.runtime.maven.dev;

import io.vidocq.runtime.devservices.host.SecretMasking;

import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * How the secrets of a test run's dev services reach its tests (BUG-20261219-42): the run's Maven gets the path of the
 * file that holds them, never their values.
 *
 * <p>Through {@code vidocq-runtime-junit}, by default: its session listener reads the file the run names in
 * {@value #FILE_PROPERTY} and sets each property the test JVM does not set yet. Surefire sees the path alone.</p>
 *
 * <p>Without {@code vidocq-runtime-junit} on the test class path, nothing in the test JVM reads that file: the run
 * names it in Surefire's {@code systemPropertiesFile}, and Surefire copies the values into the files of
 * {@code target/surefire/} it hands its forked JVM, created with the default permissions of new files. The first run
 * that does so says it, once.</p>
 */
final class SecretsRoute {

    /** The system property that names the file of secrets; a copy of it lives in {@code vidocq-runtime-junit}. */
    static final String FILE_PROPERTY = "vidocq.dev.secrets-file";

    /** The user property of Surefire's {@code systemPropertiesFile}. */
    static final String SUREFIRE_PROPERTY = "surefire.systemPropertiesFile";

    /** The artifacts that bring the session listener that reads {@value #FILE_PROPERTY}. */
    private static final Set<String> LISTENER_ARTIFACTS =
            Set.of("vidocq-runtime-junit", "vidocq-runtime-junit-mockito");

    private static final String SUREFIRE = "maven-surefire-plugin";

    /** Through {@code vidocq-runtime-junit}'s session listener. */
    static final SecretsRoute LISTENER = new SecretsRoute(FILE_PROPERTY, null);

    private final String property;
    private final Consumer<String> warn;
    private final AtomicBoolean warned = new AtomicBoolean();

    private SecretsRoute(String property, Consumer<String> warn) {
        this.property = property;
        this.warn = warn;
    }

    /** Through Surefire's {@code systemPropertiesFile}; {@code warn} hears it once, at the first run with secrets. */
    static SecretsRoute surefire(Consumer<String> warn) {
        return new SecretsRoute(SUREFIRE_PROPERTY, warn);
    }

    /** The route the tests of {@code project} allow: {@link #LISTENER} when they have {@code vidocq-runtime-junit}. */
    static SecretsRoute of(MavenProject project, Consumer<String> warn) {
        return loadsSecrets(project) ? LISTENER : surefire(warn);
    }

    /**
     * Whether {@code project} declares, or resolved, {@code vidocq-runtime-junit} or {@code vidocq-runtime-junit-mockito},
     * which brings it: {@code vidocq:dev} resolves the runtime scope only, so a test dependency shows in the
     * declared ones.
     */
    static boolean loadsSecrets(MavenProject project) {
        return project.getDependencies().stream().anyMatch(d -> isListener(d.getGroupId(), d.getArtifactId()))
                || project.getArtifacts().stream().anyMatch(a -> isListener(a.getGroupId(), a.getArtifactId()));
    }

    private static boolean isListener(String groupId, String artifactId) {
        return "io.vidocq.runtime".equals(groupId) && LISTENER_ARTIFACTS.contains(artifactId);
    }

    /**
     * What, in the configuration of {@code project}'s Surefire, global or of an execution, takes precedence over the
     * secrets of the dev services: a {@code systemPropertiesFile}, which replaces the file of secrets when the route
     * is Surefire's, and a {@code systemPropertyVariables} entry whose key names a secret, whose value the tests get
     * in place of the dev service's.
     */
    static List<String> overrides(MavenProject project) {
        List<String> warnings = new ArrayList<>();
        project.getBuild().getPlugins().stream()
                .filter(p -> SUREFIRE.equals(p.getArtifactId()) && "org.apache.maven.plugins".equals(p.getGroupId()))
                .flatMap(p -> Stream.concat(Stream.of(p.getConfiguration()),
                        p.getExecutions().stream().map(PluginExecution::getConfiguration)))
                .filter(Xpp3Dom.class::isInstance).map(Xpp3Dom.class::cast)
                .forEach(configuration -> overrides(configuration, warnings));
        return warnings;
    }

    private static void overrides(Xpp3Dom configuration, List<String> warnings) {
        if (configuration.getChild("systemPropertiesFile") != null) {
            warnings.add(SUREFIRE + " sets systemPropertiesFile: without vidocq-runtime-junit on the test class path, it"
                    + " replaces the file that carries the dev services' secrets, and the tests do not get them.");
        }
        Xpp3Dom variables = configuration.getChild("systemPropertyVariables");
        if (variables == null) {
            return;
        }
        for (Xpp3Dom variable : variables.getChildren()) {
            if (SecretMasking.isSecret(variable.getName())) {
                warnings.add(SUREFIRE + " sets " + variable.getName() + " in systemPropertyVariables: the tests get"
                        + " that value, not the dev service's.");
            }
        }
    }

    /** {@code -D<property>=<file>}, the option of the run's Maven that names {@code file}. */
    String option(Path file) {
        return "-D" + property + "=" + file.toAbsolutePath();
    }

    /** A run hands secrets over this route: Surefire's says it, the first time. */
    void used() {
        if (warn != null && warned.compareAndSet(false, true)) {
            warn.accept("Tests: vidocq-runtime-junit is not on the test class path, so the dev services' secrets reach"
                    + " the tests through Surefire's systemPropertiesFile, and Surefire copies them into"
                    + " target/surefire/ with the default permissions of new files, which other accounts of this"
                    + " machine may read. Add io.vidocq.runtime:vidocq-runtime-junit as a test dependency to keep them"
                    + " in a file only you read. Surefire also copies them into the reports of"
                    + " target/surefire-reports/, which each run with secrets closes to the other accounts.");
        }
    }
}

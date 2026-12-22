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

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the API compatibility gate compares for this module (Vidocq/vidocq#288), computed from the module itself and
 * handed to {@code japicmp-maven-plugin} through project properties; the parent binds it at {@code process-classes},
 * in its {@code quality} profile, before japicmp runs at {@code verify}.
 *
 * <ul>
 * <li>{@code vidocq.japicmp.includes}: the packages {@code module-info.class} exports to every module, those named
 * {@code internal} left out ({@link ExportedPackages}); an {@code exports ... to} is not API.</li>
 * <li>{@code vidocq.japicmp.excludes}: the {@code internal} packages, the packages below an API package that are not
 * API ({@code exports ... to}), then the elements of the reviewed {@code japicmp-excludes.txt} of the module
 * ({@link ApiExclusions}): japicmp's filter for a package takes the packages below it.</li>
 * <li>{@code vidocq.japicmp.old-version-pattern}: the release to compare with, the latest one
 * ({@code \d+\.\d+\.\d+}, a release candidate is not one) or, with {@code japicmp.baseline}, that version.</li>
 * <li>{@code japicmp.skip}: set to {@code true} when there is nothing to compare, a pom, a module that exports to
 * named modules only, or one named in {@code japicmp.out-of-scope}.</li>
 * </ul>
 */
@Mojo(name = "api-scope",
      defaultPhase = LifecyclePhase.PROCESS_CLASSES,
      requiresDependencyResolution = ResolutionScope.NONE,
      threadSafe = true)
public class ApiScopeMojo extends AbstractMojo {

    private static final String LOG_PREFIX = "API scope: ";
    /** The {@code internal} convention for the release too, which may name a package this build no longer has. */
    private static final String INTERNAL_PACKAGES = "*.internal";
    private static final String LATEST_RELEASE = "\\d+\\.\\d+\\.\\d+";

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    /** The classes the module compiled, where {@code module-info.class} is. */
    @Parameter(defaultValue = "${project.build.outputDirectory}", required = true)
    File classesDirectory;

    /** The reviewed exclusions of the module. */
    @Parameter(defaultValue = "${project.basedir}/" + ApiExclusions.FILE_NAME, required = true)
    File excludesFile;

    /** Compare nothing: japicmp itself skips with the same property. */
    @Parameter(property = "japicmp.skip", defaultValue = "false")
    boolean skip;

    /** The artifactIds outside the 1.x promise, separated by commas. */
    @Parameter(property = "japicmp.out-of-scope", defaultValue = "")
    String outOfScope;

    /** The version to compare with; empty, the latest release. */
    @Parameter(property = "japicmp.baseline", defaultValue = "")
    String baseline;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip || "pom".equals(project.getPackaging())) {
            return;
        }
        Properties properties = project.getProperties();
        properties.setProperty("vidocq.japicmp.old-version-pattern", pattern(baseline));
        if (outOfScope(project.getArtifactId())) {
            leaveOut("outside the 1.x promise (japicmp.out-of-scope)");
            return;
        }
        ExportedPackages.Api api;
        try {
            api = ExportedPackages.of(classesDirectory.toPath());
            properties.setProperty("vidocq.japicmp.excludes", excludes(api.hidden()));
        } catch (IOException e) {
            throw new MojoExecutionException(LOG_PREFIX + "cannot read " + classesDirectory, e);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(LOG_PREFIX + e.getMessage(), e);
        }
        List<String> packages = api.packages();
        if (packages.isEmpty()) {
            leaveOut("no package exported to every module");
            return;
        }
        properties.setProperty("vidocq.japicmp.includes", String.join(";", packages));
        getLog().info(LOG_PREFIX + packages.size() + " exported package" + (packages.size() == 1 ? "" : "s")
                + " compared: " + String.join(", ", packages));
    }

    private void leaveOut(String reason) {
        project.getProperties().setProperty("japicmp.skip", "true");
        getLog().info(LOG_PREFIX + "nothing to compare, " + reason);
    }

    private boolean outOfScope(String artifactId) {
        Set<String> names = Arrays.stream(outOfScope == null ? new String[0] : outOfScope.split(","))
                .map(String::strip)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());
        return names.contains(artifactId);
    }

    /** The {@code internal} packages, the packages below an API package that are not API, then the reviewed entries. */
    private String excludes(List<String> hidden) throws IOException {
        List<ApiExclusions.Entry> entries = ApiExclusions.read(excludesFile.toPath());
        for (ApiExclusions.Entry entry : entries) {
            getLog().info(LOG_PREFIX + "let through since " + entry.date() + ": " + entry.element() + " (" + entry.reason() + ")");
        }
        return Stream.of(Stream.of(INTERNAL_PACKAGES), hidden.stream(), entries.stream().map(ApiExclusions.Entry::element))
                .flatMap(Function.identity())
                .collect(Collectors.joining(";"));
    }

    /** The baseline as a regular expression: the version itself, its dots and plus signs escaped. */
    private static String pattern(String version) {
        if (version == null || version.isBlank()) {
            return LATEST_RELEASE;
        }
        return version.strip().replaceAll("([.+()\\[\\]{}^$|?*\\\\])", "\\\\$1");
    }
}

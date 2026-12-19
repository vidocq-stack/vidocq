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
package io.vidocq.runtime.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What {@code vidocq:test-path} gives a test JVM that Surefire starts on the class path: the module path of the
 * application's libraries, without {@code target/classes} and {@code target/test-classes}, at the end of
 * {@code argLine}, and those libraries off the class path. The rule of {@code vidocq:run}: a module is not on both
 * paths. The application module is then only in the layer of the in-process {@code @VidocqTest}, and a
 * {@link java.util.ServiceLoader} finds each of its providers once (BUG-20261219-60); under Surefire's module path, the
 * JVM resolved it into the boot layer too.
 */
final class TestModulePath {

    static final String SUREFIRE = "org.apache.maven.plugins:maven-surefire-plugin";
    /** Surefire's switch, and the property its parameter reads. */
    static final String USE_MODULE_PATH = "useModulePath";
    static final String USE_MODULE_PATH_PROPERTY = "surefire.useModulePath";
    static final String ARG_LINE = "argLine";
    /** What Surefire replaces with the {@code argLine} property when the test JVM starts, after this goal ran. */
    static final String LATE_ARG_LINE = "@{argLine}";
    /** The property of Surefire's {@code classpathDependencyExcludes}. */
    static final String EXCLUDES_PROPERTY = "maven.test.dependency.excludes";
    static final String EXCLUDES_PARAMETER = "classpathDependencyExcludes";
    /** Every module of the module path is resolved, as in {@code vidocq:dev} and the packaged application. */
    static final String ADD_MODULES = "--add-modules ALL-MODULE-PATH";

    private static final String DEFAULT_TEST = "default-test";
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^}]+)}");
    private static final Pattern BLANK = Pattern.compile("\\s");

    private TestModulePath() {}

    /**
     * Whether Surefire runs the tests on the class path: {@code useModulePath} is {@code false} in the configuration
     * of its {@code test} execution, or of the plugin, else in the property, the command line's first. An expression in
     * the configuration is read from the properties too.
     */
    static boolean onTheClassPath(Plugin surefire, Properties user, Properties project) {
        String configured = configured(surefire, USE_MODULE_PATH);
        String property = USE_MODULE_PATH_PROPERTY;
        if (configured != null) {
            var expression = EXPRESSION.matcher(configured.strip());
            if (!expression.matches()) {
                return "false".equalsIgnoreCase(configured.strip());
            }
            property = expression.group(1);
        }
        String value = user.getProperty(property, project.getProperty(property));
        return value != null && "false".equalsIgnoreCase(value.strip());
    }

    /**
     * Why {@code argLine} cannot carry the module path to the test JVM, or {@code null} when it can: the configuration
     * names an {@code argLine} without {@value #LATE_ARG_LINE}, or the command line sets the property, over the one
     * this goal sets.
     */
    static String blocked(Plugin surefire, Properties user) {
        String configured = configured(surefire, ARG_LINE);
        if (configured != null && !configured.contains(LATE_ARG_LINE)) {
            return "Surefire's <argLine> does not hold " + LATE_ARG_LINE;
        }
        if (configured == null && user.getProperty(ARG_LINE) != null) {
            return "-DargLine on the command line replaces the argLine of the build";
        }
        return null;
    }

    /** {@code current}, then the module path {@code modulePath} and {@value #ADD_MODULES}, once. */
    static String argLine(String current, String modulePath) {
        String quoted = BLANK.matcher(modulePath).find() ? '"' + modulePath + '"' : modulePath;
        String added = "--module-path " + quoted + " " + ADD_MODULES;
        String before = current == null ? "" : current.strip();
        if (before.contains(added)) {
            return before;
        }
        return before.isEmpty() ? added : before + " " + added;
    }

    /** Whether the configuration names the libraries Surefire leaves off the class path itself. */
    static boolean excludesConfigured(Plugin surefire) {
        return configured(surefire, EXCLUDES_PARAMETER) != null;
    }

    /**
     * {@code current}, then {@code groupId:artifactId} of each jar of the compile and runtime scopes, which the module
     * path holds: Surefire leaves them off the class path. A library that a test-scoped artifact shares the
     * {@code groupId:artifactId} of stays, as the test needs that one.
     */
    static String excludes(String current, Collection<Artifact> artifacts) {
        Set<String> tested = new LinkedHashSet<>();
        Set<String> libraries = new LinkedHashSet<>();
        for (Artifact artifact : artifacts) {
            String key = artifact.getGroupId() + ":" + artifact.getArtifactId();
            if (Artifact.SCOPE_TEST.equals(artifact.getScope())) {
                tested.add(key);
            } else if (VidocqTestPathMojo.onTheRuntimePath(artifact)) {
                libraries.add(key);
            }
        }
        libraries.removeAll(tested);
        Set<String> entries = new LinkedHashSet<>();
        if (current != null) {
            for (String entry : current.split(",", -1)) {
                if (!entry.isBlank()) {
                    entries.add(entry.strip());
                }
            }
        }
        entries.addAll(libraries);
        return String.join(",", entries);
    }

    /** The value {@code name} has in the configuration of Surefire's {@code test} execution, else of the plugin. */
    private static String configured(Plugin surefire, String name) {
        if (surefire == null) {
            return null;
        }
        for (PluginExecution execution : surefire.getExecutions()) {
            if (DEFAULT_TEST.equals(execution.getId())) {
                String value = child(execution.getConfiguration(), name);
                if (value != null) {
                    return value;
                }
            }
        }
        return child(surefire.getConfiguration(), name);
    }

    private static String child(Object configuration, String name) {
        if (!(configuration instanceof Xpp3Dom dom)) {
            return null;
        }
        Xpp3Dom child = dom.getChild(name);
        if (child == null) {
            return null;
        }
        if (child.getValue() != null) {
            return child.getValue();
        }
        // a list parameter (classpathDependencyExcludes) has children and no value of its own
        return child.getChildCount() > 0 ? "" : null;
    }
}

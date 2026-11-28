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
package io.vidocq.runtime.cli.build;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The Maven goals {@code vidocq dev} and {@code vidocq run} delegate to. Both run the
 * project the way its build does — compiled sources, its dependencies and extensions on the
 * module path — which only the Vidocq Maven plugin can assemble; the CLI's own JVM holds none
 * of them.
 *
 * <p>Pure: the options become {@code -D} arguments of the plugin's goals.</p>
 */
public final class RunGoals {

    /**
     * The canonical key of the {@code default} Chappe listener, not the {@code vidocq.http.port}
     * alias: a system property outranks the project's files, and within one source this key
     * outranks the alias, so an explicit {@code --port} wins whatever the project configured.
     */
    private static final String PORT_KEY = "vidocq.chappe.listener.default.port";

    /** The phase every run goal starts after: the goals read {@code target/classes}. */
    private static final String PROCESS_CLASSES = "process-classes";

    private RunGoals() {}

    /**
     * {@code vidocq:dev} after {@code process-classes}: the goal starts from
     * {@code target/classes} and only recompiles on a change. A compile error does not stop Maven before the goal
     * ({@code maven.compiler.failOnError=false}): the goal reports it and waits for a fix (BUG-20261030-12).
     */
    public static List<String> dev(String profile, boolean portExplicit, int port, boolean debug) {
        return dev(profile, portExplicit, port, debug, HttpsOptions.NONE);
    }

    /**
     * {@link #dev(String, boolean, int, boolean)} with the HTTPS options: the port, the certificate and the key are
     * system properties of the application, and {@code --https-self-signed} is the goal's own
     * {@code vidocq.dev.httpsSelfSigned}, which generates the certificate.
     */
    public static List<String> dev(String profile, boolean portExplicit, int port, boolean debug, HttpsOptions https) {
        List<String> args = new ArrayList<>(List.of(PROCESS_CLASSES, "vidocq:dev",
                "-Dmaven.compiler.failOnError=false"));
        args.add("-Dvidocq.profile=" + profile);
        List<String> properties = new ArrayList<>();
        if (portExplicit) {
            properties.add(PORT_KEY + "=" + port);
        }
        properties.addAll(https.systemProperties());
        if (!properties.isEmpty()) {
            args.add("-Dvidocq.dev.systemProperties=" + String.join(",", properties));
        }
        if (https.selfSigned()) {
            args.add("-Dvidocq.dev.httpsSelfSigned=true");
        }
        if (debug) {
            args.add("-Dvidocq.dev.debug=true");
        }
        return List.copyOf(args);
    }

    /**
     * {@code vidocq:test} after {@code process-classes}: the goal opens the dev services from
     * {@code target/classes/vidocq.properties} before its first run, which a clean project did not have yet
     * (BUG-20261030-28). Each run then compiles through its own {@code process-test-classes}. With {@code once}, the
     * goal runs every test once and ends with the verdict, for CI and scripts.
     */
    public static List<String> test(boolean once) {
        return once ? List.of(PROCESS_CLASSES, "vidocq:test", "-Dvidocq.test.once=true")
                : List.of(PROCESS_CLASSES, "vidocq:test");
    }

    /**
     * {@code vidocq:idea}; {@code check} ({@code true} or {@code strict}) only checks the configurations, and
     * {@code kind} picks the kind of run configuration. Null leaves the goal's default.
     */
    public static List<String> idea(String check, String kind) {
        List<String> args = new ArrayList<>(List.of("vidocq:idea"));
        if (check != null) {
            args.add("-Dvidocq.idea.check=" + check);
        }
        if (kind != null) {
            args.add("-Dvidocq.idea.kind=" + kind);
        }
        return List.copyOf(args);
    }

    /** {@code vidocq:vscode}; {@code check} only checks the {@code .vscode/} files. */
    public static List<String> vscode(boolean check) {
        return check ? List.of("vidocq:vscode", "-Dvidocq.vscode.check=true") : List.of("vidocq:vscode");
    }

    /** {@code vidocq:eclipse}; {@code check} only checks the {@code .eclipse/} files. */
    public static List<String> eclipse(boolean check) {
        return check ? List.of("vidocq:eclipse", "-Dvidocq.eclipse.check=true") : List.of("vidocq:eclipse");
    }

    /**
     * {@code vidocq:run}, under the name of {@code vidocq run} up to 0.4.0.
     *
     * @deprecated {@link #run(boolean, int, Path, boolean)}, the same goals
     */
    @Deprecated(since = "0.4.1", forRemoval = true)
    @SuppressWarnings("InlineMeSuggester") // @InlineMe would add Error Prone's annotations to what the CLI ships
    public static List<String> start(boolean portExplicit, int port, Path configFile, boolean debug) {
        return run(portExplicit, port, configFile, debug);
    }

    /** {@code vidocq:run}, which forks the lifecycle up to {@code process-classes} itself: {@code vidocq run}. */
    public static List<String> run(boolean portExplicit, int port, Path configFile, boolean debug) {
        return run(portExplicit, port, configFile, debug, HttpsOptions.NONE);
    }

    /**
     * {@link #run(boolean, int, Path, boolean)} with the HTTPS options, system properties of the application.
     * {@link HttpsOptions#selfSigned()} is not read: {@code vidocq:run} generates no certificate.
     */
    public static List<String> run(boolean portExplicit, int port, Path configFile, boolean debug,
                                   HttpsOptions https) {
        List<String> args = new ArrayList<>(List.of("vidocq:run"));
        List<String> properties = new ArrayList<>();
        if (portExplicit) {
            properties.add(PORT_KEY + "=" + port);
        }
        if (configFile != null) {
            properties.add("vidocq.config.file=" + configFile);
        }
        properties.addAll(https.systemProperties());
        if (!properties.isEmpty()) {
            args.add("-Dvidocq.run.systemProperties=" + String.join(",", properties));
        }
        if (debug) {
            args.add("-Dvidocq.run.debug=true");
        }
        return List.copyOf(args);
    }
}

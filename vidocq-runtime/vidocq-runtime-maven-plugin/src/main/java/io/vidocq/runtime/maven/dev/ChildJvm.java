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

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Forked child JVM launched exactly like the production runtime — strict
 * module-path, no classpath. The dev mode kills and respawns this process on
 * every accepted source changes (Approach A in {@code DEBUGMODE.md}); {@code vidocq:run}
 * starts one and waits for it.
 *
 * <p>{@link #stop(Duration)} sends a SIGTERM-equivalent ({@link Process#destroy()})
 * and waits for the screed drain to complete. If the child has not exited after
 * the grace period, {@link Process#destroyForcibly()} takes over.</p>
 *
 * <p>The system properties of the launch, a dev service's password among them, go to an argument file of the temporary
 * directory, created {@code rw-------} where the file system has POSIX permissions, which the command line names in
 * their place and which is deleted once the child exited or was stopped: on the command line, any local user would
 * read them with {@code ps} (BUG-20261219-42). The {@code java} launcher reads that file itself, so it must outlive
 * the start. A Maven killed outright ({@code SIGKILL}) deletes nothing: the file stays in the temporary directory,
 * still {@code rw-------}.</p>
 */
public final class ChildJvm {

    /** Java executable, resolved once from {@code java.home}. */
    private static final String JAVA_BIN = resolveJavaBin();

    private final ProcessBuilder builder;
    /** The {@code -D} options of the argument file, and where the command line names that file. */
    private final List<String> options;
    private final int optionsAt;
    private Process process;
    private Path argFile;
    /** Completes with the exit code once the child exited and its argument file was deleted. */
    private CompletableFuture<Integer> ended;
    private volatile boolean stoppedByHost;

    private ChildJvm(ProcessBuilder builder, List<String> options, int optionsAt) {
        this.builder = builder;
        this.options = List.copyOf(options);
        this.optionsAt = optionsAt;
    }

    /**
     * Builder helper — produces a ChildJvm bound to the given module path /
     * main module / extra JVM args. The {@code workingDir} is the project base
     * dir, so the child sees the user's {@code application.properties} /
     * {@code vidocq.properties} the same way a {@code mvn exec:java} would.
     *
     * <p>Two launch shapes:
     * <ul>
     *   <li>{@code appPath} non-empty — <b>universal-loader mode</b>: the application
     *       archives stay off the module path and are handed to the runtime through
     *       {@code -Dvidocq.app.path} (child module layer defined by the Vauban class
     *       loader); the root module is always the runtime, and {@code mainClass} (when
     *       given) becomes {@code -Dvidocq.app.main}, run through the layer.</li>
     *   <li>{@code appPath} null/empty — legacy shape: everything on the module path,
     *       {@code --module mainModule[/mainClass]}.</li>
     * </ul>
     */
    public static ChildJvm of(List<Path> modulePath,
                              List<Path> appPath,
                              String mainModule,
                              String mainClass,
                              List<String> extraJvmArgs,
                              Map<String, String> systemProps,
                              Path workingDir) {
        return of(new Application(modulePath, appPath, mainModule, mainClass), extraJvmArgs, systemProps, workingDir,
                List.of());
    }

    /**
     * What the child runs: the module path, the application path ({@code null} or empty for the legacy shape), the
     * main module and the main class ({@code null} or blank for the module's own).
     */
    public record Application(List<Path> modulePath, List<Path> appPath, String mainModule, String mainClass) {}

    /**
     * The option that names the application in layer mode: its main class, which the runtime runs in the layer, else
     * its module, which the runtime's main finds nowhere else (BUG-20261115-08).
     */
    private static java.util.Optional<String> applicationOption(String mainModule, String mainClass) {
        if (mainClass != null && !mainClass.isBlank()) {
            return java.util.Optional.of("-Dvidocq.app.main=" + mainClass);
        }
        if (mainModule != null && !mainModule.isBlank()) {
            return java.util.Optional.of("-Dvidocq.app.module=" + mainModule.strip());
        }
        return java.util.Optional.empty();
    }

    /**
     * Same launch, with {@code appArgs} appended after the main module reference: they reach the
     * application's {@code main(String[])} exactly as they would on a command line.
     */
    public static ChildJvm of(Application application,
                              List<String> extraJvmArgs,
                              Map<String, String> systemProps,
                              Path workingDir,
                              List<String> appArgs) {
        List<Path> modulePath = application.modulePath();
        List<Path> appPath = application.appPath();
        String mainModule = application.mainModule();
        String mainClass = application.mainClass();
        boolean layerMode = appPath != null && !appPath.isEmpty();
        List<String> command = new ArrayList<>();
        command.add(JAVA_BIN);

        // The common pool's workers get the application's loader (BUG-20261118-93); a -D of the caller comes after,
        // and wins.
        command.add(io.vidocq.runtime.maven.CommonPoolOption.OPTION);
        // System properties — at minimum -Dvidocq.profile=dev (caller injects it): the argument file, named here.
        List<String> options = new ArrayList<>();
        for (Map.Entry<String, String> e : systemProps.entrySet()) {
            options.add("-D" + e.getKey() + "=" + e.getValue());
        }
        int optionsAt = command.size();
        if (layerMode) {
            command.add("-Dvidocq.app.path=" + joinPath(appPath));
            applicationOption(mainModule, mainClass).ifPresent(command::add);
        } else {
            // The legacy launch has no application layer: a trampoline main must not load the application a second
            // time into one (BUG-20261114-10).
            command.add("-D" + io.vidocq.runtime.core.LayerSplit.OFF_PROPERTY + "=true");
        }

        if (extraJvmArgs != null) {
            command.addAll(extraJvmArgs);
        }

        command.add("--module-path");
        command.add(joinPath(modulePath));
        // Resolve every module on the path, not only the main module's `requires` closure — utility
        // modules loaded reflectively (JDBC drivers, a library's optional dependencies, …) are otherwise absent from the
        // module graph and fail at runtime. Mirrors the production launcher (Dockerfile / jlink image).
        command.add("--add-modules");
        command.add(layerMode ? io.vidocq.runtime.maven.ApplicationLaunch.addModules(appPath) : "ALL-MODULE-PATH");
        command.add("--module");
        String moduleRef;
        if (layerMode) {
            moduleRef = "io.vidocq.runtime.core/io.vidocq.runtime.core.Vidocq";
        } else {
            moduleRef = (mainClass == null || mainClass.isBlank())
                    ? mainModule
                    : mainModule + "/" + mainClass;
        }
        command.add(moduleRef);
        if (appArgs != null) {
            command.addAll(appArgs);
        }

        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectErrorStream(true)
                .inheritIO();
        return new ChildJvm(pb, options, optionsAt);
    }

    /**
     * The assembled command line (tests): once {@link #start()} wrote the argument file, it names it where the system
     * properties stand; before, they are not on it.
     */
    public List<String> command() {
        return List.copyOf(builder.command());
    }

    /** Start the child process. Returns the spawned PID for logging. */
    public long start() throws IOException {
        Path file = options.isEmpty() ? null : OwnerOnlyFile.argFile(options);
        if (file != null) {
            List<String> command = new ArrayList<>(builder.command());
            command.add(optionsAt, "@" + file);
            builder.command(command);
        }
        try {
            process = builder.start();
        } catch (IOException e) {
            OwnerOnlyFile.delete(file);
            throw e;
        }
        argFile = file;
        ended = process.onExit().thenApply(exited -> {
            OwnerOnlyFile.delete(file);
            return exited.exitValue();
        });
        return process.pid();
    }

    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    /**
     * Send a graceful termination signal and wait up to {@code grace} for the
     * child to exit. If it is still alive when the deadline passes, force-kill
     * it. This ordering matches what the user gets from Ctrl+C in a normal
     * Vidocq run — chappe's shutdown hook drains in-flight connections.
     */
    public void stop(Duration grace) throws InterruptedException {
        stoppedByHost = true;
        if (process == null || !process.isAlive()) {
            return;
        }
        process.destroy();
        boolean exited = process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS);
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
        OwnerOnlyFile.delete(argFile);
    }

    /**
     * Waits for the child to exit and returns its exit code — what {@code vidocq:run} propagates as
     * the result of the goal. Returns {@code 0} when no process was ever started. The argument file is deleted then.
     */
    public int waitFor() throws InterruptedException {
        if (process == null) {
            return 0;
        }
        int code = process.waitFor();
        OwnerOnlyFile.delete(argFile);
        return code;
    }

    /**
     * Completes with the exit code when the child ends, whoever ended it, once its argument file was deleted; never
     * completes before {@link #start()}.
     */
    public CompletableFuture<Integer> onExit() {
        return ended == null ? new CompletableFuture<>() : ended.copy();
    }

    /** Whether the host asked this child to stop ({@link #stop(Duration)}), as opposed to the child ending by itself. */
    public boolean stoppedByHost() {
        return stoppedByHost;
    }

    private static String joinPath(List<Path> entries) {
        String sep = System.getProperty("path.separator");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(entries.get(i).toString());
        }
        return sb.toString();
    }

    private static String resolveJavaBin() {
        String home = System.getProperty("java.home");
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return home + "/bin/" + (windows ? "java.exe" : "java");
    }
}

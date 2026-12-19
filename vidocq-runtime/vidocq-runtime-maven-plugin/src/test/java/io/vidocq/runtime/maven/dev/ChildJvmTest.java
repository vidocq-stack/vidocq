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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ModuleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Smoke coverage of {@link ChildJvm}. We can't easily spin a real Vidocq
 * module path from a unit test, but we can verify that the process lifecycle
 * (start → isAlive → stop) behaves correctly against a trivial JVM that just
 * prints {@code -version} and exits.
 */
class ChildJvmTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void start_then_stop_completes_within_grace(@TempDir Path tmp) throws Exception {
        // --module-path emptyDir --module unknown will fail-fast at the JVM
        // level, but the lifecycle (start → exit) still applies and is what
        // we want to exercise here.
        ChildJvm jvm = ChildJvm.of(
                List.of(tmp),
                List.of(),
                "no.such.module",
                null,
                List.of("-Xshare:off"),
                Map.of("vidocq.profile", "dev"),
                tmp);

        long pid = jvm.start();
        assertTrue(pid > 0, "spawned PID must be positive");

        // The child will exit on its own (unknown module) — wait for it, then
        // call stop() and verify isAlive() stays false.
        assertTrue(Poll.until(Duration.ofSeconds(20), () -> !jvm.isAlive()), "an unknown module ends the child");
        assertNotEquals(0, jvm.onExit().get(5, TimeUnit.SECONDS), "onExit gives the child's own exit code");
        assertTrue(jvm.command().stream().filter(a -> a.startsWith("@")).map(a -> Path.of(a.substring(1)))
                .noneMatch(Files::exists), "onExit completes once the argument file is deleted");
        assertFalse(jvm.stoppedByHost(), "the child ended by itself");
        jvm.stop(Duration.ofSeconds(5));
        assertFalse(jvm.isAlive(), "child JVM should have exited");
        assertTrue(jvm.stoppedByHost());
    }

    @Test
    void layer_mode_boots_the_runtime_and_hands_the_app_over_via_properties(@TempDir Path tmp) {
        ChildJvm jvm = ChildJvm.of(
                List.of(tmp.resolve("libs")),
                List.of(tmp.resolve("classes")),
                "com.example.app",
                "com.example.app.Main",
                List.of(),
                Map.of("vidocq.profile", "dev"),
                tmp);

        var command = jvm.command();
        assertTrue(command.contains("-Dvidocq.app.path=" + tmp.resolve("classes")),
                "app classes travel through vidocq.app.path: " + command);
        assertTrue(command.contains("-Dvidocq.app.main=com.example.app.Main"),
                "the app main runs through the layer: " + command);
        assertTrue(command.contains(io.vidocq.runtime.maven.CommonPoolOption.OPTION),
                "the common pool's workers get the application's loader (BUG-20261118-93): " + command);
        assertEquals("io.vidocq.runtime.core/io.vidocq.runtime.core.Vidocq",
                command.get(command.size() - 1),
                "the root module is always the runtime in layer mode");
        int mp = command.indexOf("--module-path");
        assertEquals(tmp.resolve("libs").toString(), command.get(mp + 1),
                "the module path carries only the dependencies");
    }

    /**
     * Without a main class the runtime's main runs, and finds the application module nowhere else: what reads it, such
     * as Noether's default persistence unit, failed at start (BUG-20261115-08).
     */
    @Test
    void layer_mode_names_the_application_module_without_a_main_class(@TempDir Path tmp) {
        ChildJvm jvm = ChildJvm.of(List.of(tmp.resolve("libs")), List.of(tmp.resolve("classes")), "com.example.app",
                null, List.of(), Map.of(), tmp);

        var command = jvm.command();
        assertTrue(command.contains("-Dvidocq.app.module=com.example.app"), command.toString());
        assertTrue(command.stream().noneMatch(a -> a.startsWith("-Dvidocq.app.main=")), command.toString());

        var unnamed = ChildJvm.of(List.of(tmp.resolve("libs")), List.of(tmp.resolve("classes")), " ", null, List.of(),
                Map.of(), tmp).command();
        assertTrue(unnamed.stream().noneMatch(a -> a.startsWith("-Dvidocq.app.module=")), unnamed.toString());
    }

    /** An exploded module whose descriptor requires {@code required}, besides java.base. */
    static Path moduleRequiring(Path dir, String name, String... required) throws Exception {
        Files.createDirectories(dir);
        Files.write(dir.resolve("module-info.class"), ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of(name),
                mb -> {
                    mb.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null);
                    for (String r : required) {
                        mb.requires(ModuleDesc.of(r), 0, null);
                    }
                })));
        return dir;
    }

    /**
     * The application layer is a child of the boot layer, and a JDK module can only be defined in the boot layer:
     * one an application module requires must be resolved there (vidocq#254, Vaadin's flow-data needs java.sql).
     */
    @Test
    void layer_mode_adds_the_jdk_modules_the_application_requires(@TempDir Path tmp) throws Exception {
        Path classes = moduleRequiring(tmp.resolve("classes"), "com.example.app", "java.sql");
        Path lib = moduleRequiring(tmp.resolve("flow-data"), "flow.data", "java.sql", "java.desktop");

        ChildJvm jvm = ChildJvm.of(List.of(tmp.resolve("libs")), List.of(classes, lib), "com.example.app",
                "com.example.app.Main", List.of(), Map.of(), tmp);

        var command = jvm.command();
        int add = command.indexOf("--add-modules");
        assertEquals("ALL-MODULE-PATH,java.desktop,java.sql", command.get(add + 1), command.toString());
    }

    @Test
    void legacy_mode_keeps_the_module_main_launch(@TempDir Path tmp) {
        ChildJvm jvm = ChildJvm.of(
                List.of(tmp.resolve("classes"), tmp.resolve("libs")),
                List.of(),
                "com.example.app",
                "com.example.app.Main",
                List.of(),
                Map.of(),
                tmp);

        var command = jvm.command();
        assertEquals("com.example.app/com.example.app.Main", command.get(command.size() - 1));
        assertTrue(command.stream().noneMatch(a -> a.startsWith("-Dvidocq.app.path=")),
                "no layer hand-over in legacy mode: " + command);
        // A trampoline main must not load the application a second time into a layer (BUG-20261114-10).
        assertTrue(command.contains("-Dvidocq.app.layer.off=true"), command.toString());
    }

    @Test
    void layer_mode_leaves_the_layer_on(@TempDir Path tmp) {
        ChildJvm jvm = ChildJvm.of(List.of(tmp.resolve("libs")), List.of(tmp.resolve("classes")), "com.example.app",
                "com.example.app.Main", List.of(), Map.of(), tmp);

        assertTrue(jvm.command().stream().noneMatch(a -> a.startsWith("-Dvidocq.app.layer.off")),
                jvm.command().toString());
    }

    /**
     * A system property, a dev service's password for one, reaches the child through an argument file only its owner
     * reads, which is deleted once the child exited: on its command line, any local user would read it with
     * {@code ps} (BUG-20261219-42). The value keeps its blanks, quotes and backslashes.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void system_properties_reach_the_child_through_an_argument_file_not_its_command_line(@TempDir Path tmp)
            throws Exception {
        String secret = "s3cret \"quoted\" C:\\dir\\ #x";
        Path modules = probe(tmp);
        Path seen = tmp.resolve("seen.txt");
        Path arguments = tmp.resolve("arguments.txt");
        ChildJvm jvm = ChildJvm.of(new ChildJvm.Application(List.of(modules), List.of(), "probe", "probe.Main"),
                List.of(), Map.of("vidocq.pool.password", secret), tmp,
                List.of(seen.toString(), arguments.toString()));

        jvm.start();

        assertEquals(0, jvm.waitFor());
        assertEquals(secret, Files.readString(seen), "the child got the property");
        assertTrue(jvm.command().stream().noneMatch(a -> a.contains("s3cret")), jvm.command().toString());
        assertFalse(Files.readString(arguments).contains("s3cret"), Files.readString(arguments));
        Path argFile = Path.of(jvm.command().stream().filter(a -> a.startsWith("@")).findFirst().orElseThrow()
                .substring(1));
        assertFalse(Files.exists(argFile), "the argument file outlived the child");
    }

    /** The host that stops a running child deletes its argument file; a child never started waits for nothing. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void stopping_a_running_child_deletes_its_argument_file(@TempDir Path tmp) throws Exception {
        Path seen = tmp.resolve("seen.txt");
        ChildJvm jvm = ChildJvm.of(new ChildJvm.Application(List.of(probe(tmp)), List.of(), "probe", "probe.Main"),
                List.of(), Map.of("vidocq.pool.password", "s3cret"), tmp,
                List.of(seen.toString(), tmp.resolve("arguments.txt").toString(), "wait"));
        assertEquals(0, jvm.waitFor(), "nothing started yet");
        assertFalse(jvm.onExit().isDone(), "nothing started yet");

        jvm.start();
        assertTrue(Poll.until(Duration.ofSeconds(30), () -> Files.exists(seen)), "the child read its properties");
        jvm.stop(Duration.ofSeconds(5));

        Path argFile = Path.of(jvm.command().stream().filter(a -> a.startsWith("@")).findFirst().orElseThrow()
                .substring(1));
        assertFalse(Files.exists(argFile), "the argument file of a stopped child");
    }

    /** A child that cannot start leaves no argument file behind. */
    @Test
    void a_child_that_cannot_start_leaves_no_argument_file(@TempDir Path tmp) {
        ChildJvm jvm = ChildJvm.of(new ChildJvm.Application(List.of(tmp), List.of(), "probe", "probe.Main"),
                List.of(), Map.of("vidocq.pool.password", "s3cret"), tmp.resolve("no-such-directory"), List.of());

        assertThrows(java.io.IOException.class, jvm::start);

        Path argFile = Path.of(jvm.command().stream().filter(a -> a.startsWith("@")).findFirst().orElseThrow()
                .substring(1));
        assertFalse(Files.exists(argFile), "the argument file of a child that never started");
    }

    /** No system property, no argument file. */
    @Test
    void no_system_property_no_argument_file(@TempDir Path tmp) throws Exception {
        ChildJvm jvm = ChildJvm.of(new ChildJvm.Application(List.of(probe(tmp)), List.of(), "probe", "probe.Main"),
                List.of(), Map.of(), tmp, List.of(tmp.resolve("a").toString(), tmp.resolve("b").toString()));

        jvm.start();

        assertEquals(0, jvm.waitFor());
        assertTrue(jvm.command().stream().noneMatch(a -> a.startsWith("@")), jvm.command().toString());
    }

    /**
     * Compiles a module {@code probe} whose main writes {@code vidocq.pool.password} to the file of its first argument,
     * and the arguments of its own JVM, as the system reports them, to the file of its second.
     */
    private static Path probe(Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/probe"));
        Path moduleInfo = Files.writeString(tmp.resolve("src/module-info.java"), "module probe {}\n");
        Path main = Files.writeString(src.resolve("Main.java"), """
                package probe;
                public class Main {
                    public static void main(String[] args) throws Exception {
                        java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]),
                                System.getProperty("vidocq.pool.password", ""));
                        java.nio.file.Files.writeString(java.nio.file.Path.of(args[1]), String.join("\\n",
                                ProcessHandle.current().info().arguments().orElse(new String[0])));
                        if (args.length > 2) {
                            Thread.sleep(60_000);
                        }
                    }
                }
                """);
        Path out = tmp.resolve("mods/probe");
        int compiled = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", out.toString(), moduleInfo.toString(), main.toString());
        assertEquals(0, compiled, "the probe compiles");
        return tmp.resolve("mods");
    }
}

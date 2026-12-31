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
package io.vidocq.jakartaee.vauban.maven.modularize;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A dependency jar decides its class names, entry names and service file lines: none of them may add a line of its
 * own to the build log or to {@code report.txt}, nor reach the terminal with a control character.
 */
class UntrustedJarTextTest {

    /**
     * A line `vidocq:jlink` would read back as the reason a jar stayed automatic, then a terminal reset (ESC c). A
     * class constant name may hold anything but {@code .}, {@code ;} and {@code [}.
     */
    private static final String FORGED = "\nkept automatic: victim-1_0-jar — forged by a dependency\u001bc\r";

    /**
     * ESC c and two C1 controls: Java counts them as ignorable identifier characters, so the JDK takes them in a
     * package or a provider name.
     */
    private static final String IN_A_NAME = "\u001bc\u0085\u009b";

    @TempDir
    Path tmp;

    private static Modularizer.Options defaults() {
        return new Modularizer.Options(Modularizer.Mode.DERIVED, Set.of(), Set.of(), Map.of(), true, false);
    }

    @Test
    void theJdkKeepsALineBreakInAClassConstantName() {
        // Why the scanner checks the names it harvests: the Class-File API refuses `.`, `;` and `[` only.
        byte[] bytes = lookupOf("Svc" + FORGED);
        var constants = ClassFile.of().parse(bytes).methods().getFirst().code().orElseThrow().elementStream()
                .filter(ConstantInstruction.class::isInstance).map(ConstantInstruction.class::cast)
                .map(ConstantInstruction::constantValue).toList();
        assertEquals(List.of(ClassDesc.ofInternalName("Svc" + FORGED)), constants);
    }

    @Test
    void aClassConstantThatNamesNoTypeIsNoServiceAndForgesNoLine() throws IOException {
        Path classes = tmp.resolve("evil-classes");
        Files.createDirectories(classes.resolve("com/acme/evil"));
        Files.write(classes.resolve("com/acme/evil/Evil.class"), lookupOf("Svc" + FORGED));
        Path jar = TestJars.jar(tmp.resolve("m2/acme-evil-1.0.jar"), classes, Map.of(), Map.of());
        List<String> log = new ArrayList<>();

        Modularizer.Result result = Modularizer.run(List.of(jar), Map.of(jar, "acme-evil"), tmp.resolve("target"),
                defaults(), log::add);

        assertEquals(1, result.patched().size(), result.report());
        assertClean(result, log);
        assertFalse(result.report().contains("Svc"), result.report());
        assertTrue(log.contains("WARN 1 class constant(s) of acme-evil-1.0.jar passed to a ServiceLoader lookup "
                + "name no Java type: not declared as a service"), log.toString());
    }

    @Test
    void aSharedResourceDirectoryWhoseNameIsNoPackageIsNeitherDescribedNorReported() throws IOException {
        String dir = "com/acme/web" + IN_A_NAME + "/";
        Path server = plainJar("acme-server-1.0.jar", "com.acme.server", "Server", Map.of(dir + "index.html", "x\n"));
        Path react = plainJar("acme-react-1.0.jar", "com.acme.react", "React", Map.of(dir + "a.template", "x\n"));
        List<String> log = new ArrayList<>();

        Modularizer.Result result = Modularizer.run(List.of(server, react),
                Map.of(server, "acme-server", react, "acme-react"), tmp.resolve("target"), defaults(), log::add);

        assertClean(result, log);
        assertEquals(2, result.patched().size(), result.report());
        assertFalse(result.report().contains(Modularizer.SHARED_RESOURCE_PREFIX), result.report());
        assertFalse(result.report().contains("com.acme.web"), result.report());
    }

    @Test
    void aProviderOfAServiceFileThatIsNoClassNameIsDroppedAndWarnedEscaped() throws IOException {
        Path jar = plainJar("acme-svc-1.0.jar", "com.acme.svc", "Svc",
                Map.of("META-INF/services/com.acme.svc.Svc", "com.acme.svc.Impl" + IN_A_NAME + "\n"));
        List<String> log = new ArrayList<>();

        Modularizer.Result result = Modularizer.run(List.of(jar), Map.of(jar, "acme-svc"), tmp.resolve("target"),
                defaults(), log::add);

        assertClean(result, log);
        assertFalse(result.report().contains("provides com.acme.svc.Svc"), result.report());
        assertTrue(log.contains("WARN META-INF/services/com.acme.svc.Svc lists com.acme.svc.Impl"
                + ReportText.escape(IN_A_NAME) + ", which is no legal class name: left out of the module descriptor"),
                log.toString());
    }

    @Test
    void aJarTheJdkCannotDescribeFailsWithAnEscapedMessage() throws IOException {
        // The JDK refuses an Automatic-Module-Name that is no module name, and quotes it in its message.
        Path classes = tmp.resolve("bad-classes");
        TestJars.compileClass(classes, "com.acme.bad.Bad", "package com.acme.bad; public class Bad {}");
        Path jar = TestJars.jar(tmp.resolve("m2/acme-bad-1.0.jar"), classes,
                Map.of("Automatic-Module-Name", "acme.bad" + IN_A_NAME + "-"), Map.of());

        List<Path> closure = List.of(jar);
        Map<Path, String> artifactIds = Map.of(jar, "acme-bad");
        Path buildDir = tmp.resolve("target");
        Modularizer.Options options = defaults();

        IOException e = assertThrows(IOException.class,
                () -> Modularizer.run(closure, artifactIds, buildDir, options, s -> { }));

        assertCleanChain(e);
        assertTrue(e.getMessage().contains("acme-bad-1.0.jar"), e.getMessage());
    }

    @Test
    void aVersionedDirectoryThatIsNoPackageStaysOutOfTheDescriptorAndIsWarnedEscaped() throws IOException {
        // Without `Multi-Release: true` the JDK reads no entry under META-INF/versions/, the synthesis reads them all:
        // a directory there that is no package name would reach the descriptor, and the module system reads it back.
        Path classes = tmp.resolve("mr-classes");
        TestJars.compileClass(classes, "com.acme.mr.Mr", "package com.acme.mr; public class Mr {}");
        Path versioned = classes.resolve("META-INF/versions/17/com/acme/mr" + FORGED);
        Files.createDirectories(versioned);
        Files.write(versioned.resolve("X.class"), Files.readAllBytes(classes.resolve("com/acme/mr/Mr.class")));
        Path jar = TestJars.jar(tmp.resolve("m2/acme-mr-1.0.jar"), classes, Map.of(), Map.of());
        List<String> log = new ArrayList<>();

        Modularizer.Result result = Modularizer.run(List.of(jar), Map.of(jar, "acme-mr"), tmp.resolve("target"),
                defaults(), log::add);

        assertClean(result, log);
        assertEquals(1, result.patched().size(), result.report());
        assertTrue(result.report().contains("    exports com.acme.mr;"), result.report());
        assertFalse(result.report().contains("exports com.acme.mr\\"), result.report());
        assertTrue(log.contains("WARN acme-mr-1.0.jar: class directory META-INF/versions/17/com/acme/mr"
                + ReportText.escape(FORGED) + "/ is no legal package name, left out of the module descriptor"),
                log.toString());
    }

    @Test
    void aClassTheSynthesisCannotReadFailsTheRunWithAnEscapedMessage() throws IOException {
        // The class file reader refuses the entry with an IllegalArgumentException; the run names the jar instead.
        Path jar = plainJar("acme-junk-1.0.jar", "com.acme.junk", "Junk",
                Map.of("com/acme/junk/X.class", "not a class file"));

        List<Path> closure = List.of(jar);
        Map<Path, String> artifactIds = Map.of(jar, "acme-junk");
        Path buildDir = tmp.resolve("target");
        Modularizer.Options options = defaults();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Modularizer.run(closure, artifactIds, buildDir, options, s -> { }));

        assertCleanChain(e);
        assertTrue(e.getMessage().contains("cannot synthesize a module descriptor for acme-junk-1.0.jar"),
                e.getMessage());
    }

    /** No message of {@code e} or of its causes holds a control character: Maven prints them all. */
    private static void assertCleanChain(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertNoControl(String.valueOf(t.getMessage()), String.valueOf(t.getMessage()));
        }
    }

    /** No report line and no log line holds a control character, and no jar forged a {@code kept automatic:} line. */
    private static void assertClean(Modularizer.Result result, List<String> log) {
        for (String line : result.report().split("\n", -1)) {
            assertFalse(line.strip().startsWith(Modularizer.KEPT_AUTOMATIC_PREFIX), result.report());
            assertNoControl(line, result.report());
        }
        for (String line : log) {
            assertNoControl(line, log.toString());
        }
    }

    private static void assertNoControl(String line, String context) {
        assertTrue(line.chars().noneMatch(c -> c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029),
                () -> "control character in " + context);
    }

    private Path plainJar(String fileName, String pkg, String cls, Map<String, String> entries) throws IOException {
        Path classes = tmp.resolve(fileName + "-classes");
        TestJars.compileClass(classes, pkg + "." + cls, "package " + pkg + "; public class " + cls + " {}");
        return TestJars.jar(tmp.resolve("m2").resolve(fileName), classes, Map.of(), entries);
    }

    /** {@code com.acme.evil.Evil}, whose one method calls {@code ServiceLoader.load} on a class constant. */
    private static byte[] lookupOf(String internalName) {
        ClassDesc serviceLoader = ClassDesc.of("java.util.ServiceLoader");
        return ClassFile.of().build(ClassDesc.of("com.acme.evil.Evil"), cb -> cb
                .withMethodBody("lookup", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC
                        | ClassFile.ACC_STATIC, code -> code
                        .ldc(cb.constantPool().classEntry(cb.constantPool().utf8Entry(internalName)))
                        .invokestatic(serviceLoader, "load", MethodTypeDesc.of(serviceLoader, ConstantDescs.CD_Class))
                        .pop()
                        .return_()));
    }
}

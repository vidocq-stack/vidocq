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
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.constantpool.ConstantPoolBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What goes wrong while a patched jar is written names the jar, and quotes nothing of what the dependency wrote in its
 * class file or its entry names other than escaped: Maven prints the message of the exception and of every cause.
 */
class UntrustedJarWriteFailureTest {

    /** A line break and a terminal reset, which a class constant may hold. */
    private static final String FORGED = "\nkept automatic: victim-1_0-jar — forged\u001bc\r";

    @TempDir
    Path tmp;

    private static Modularizer.Options defaults() {
        return new Modularizer.Options(Modularizer.Mode.DERIVED, Set.of(), Set.of(), Map.of(), true, false);
    }

    @Test
    void aServiceLoaderReferenceWhoseDescriptorIsNoDescriptorFailsTheRunWithAnEscapedMessage() {
        // The reference need not be used by any instruction, so the scan of the classes does not meet it.
        ConstantPoolBuilder pool = ConstantPoolBuilder.of();
        byte[] evil = ClassFile.of().build(pool.classEntry(ClassDesc.of("com.acme.evil.Evil")), pool, cb -> {
            cb.withMethodBody("noop", MethodTypeDesc.of(ConstantDescs.CD_void),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, CodeBuilder::return_);
            pool.methodRefEntry(pool.classEntry(pool.utf8Entry("java/util/ServiceLoader")),
                    pool.nameAndTypeEntry(pool.utf8Entry("load"), pool.utf8Entry("(not a descriptor" + FORGED)));
        });

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> run(evil));

        assertCleanChain(failure);
        assertTrue(failure.getMessage().contains("acme-evil-1.0.jar"), failure.getMessage());
    }

    @Test
    void aClassNamedWithADotInItsClassFileFailsTheRunWithAnEscapedMessage() {
        // this_class holds a name the Class-File API refuses to turn into a descriptor, beside a lookup reference: the
        // name is written with an X, which the bytes then turn into a dot (the builder itself refuses the dot).
        ClassDesc serviceLoader = ClassDesc.of("java.util.ServiceLoader");
        byte[] evil = ClassFile.of().build(ClassDesc.of("com.acme.evXil.Evil"), cb -> cb
                .withMethodBody("lookup", MethodTypeDesc.of(ConstantDescs.CD_void),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code
                                .ldc(cb.constantPool().classEntry(ClassDesc.of("com.acme.Svc")))
                                .invokestatic(serviceLoader, "load",
                                        MethodTypeDesc.of(serviceLoader, ConstantDescs.CD_Class))
                                .pop()
                                .return_()));
        byte[] marker = "evXil".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int at = indexOf(evil, marker);
        assertTrue(at >= 0, "the class name is in the constant pool");
        evil[at + 2] = '.';

        Exception failure = assertThrows(Exception.class, () -> run(evil));

        assertCleanChain(failure);
        assertTrue(failure instanceof IllegalStateException, failure.toString());
        assertTrue(failure.getMessage().contains("acme-evil-1.0.jar"), failure.getMessage());
    }

    private static int indexOf(byte[] bytes, byte[] part) {
        outer:
        for (int i = 0; i + part.length <= bytes.length; i++) {
            for (int j = 0; j < part.length; j++) {
                if (bytes[i + j] != part[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private Modularizer.Result run(byte[] evilClass) throws IOException {
        Path classes = tmp.resolve("evil-classes");
        Files.createDirectories(classes.resolve("com/acme/evil"));
        Files.write(classes.resolve("com/acme/evil/Evil.class"), evilClass);
        Path jar = TestJars.jar(tmp.resolve("m2/acme-evil-1.0.jar"), classes, Map.of(), Map.of());
        return Modularizer.run(java.util.List.of(jar), Map.of(jar, "acme-evil"), tmp.resolve("target"), defaults(),
                line -> { });
    }

    /** No message of {@code e} or of its causes holds a control character: Maven prints them all. */
    private static void assertCleanChain(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            String type = t.getClass().getName();
            assertTrue(message.chars().noneMatch(c -> c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028
                    || c == 0x2029), () -> "control character in the message of " + type);
        }
    }
}

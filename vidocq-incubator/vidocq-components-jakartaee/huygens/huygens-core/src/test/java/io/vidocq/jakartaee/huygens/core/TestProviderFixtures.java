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
package io.vidocq.jakartaee.huygens.core;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The service declaration of {@link TestThreadContextProvider} for the tests that
 * run on the module path. A test class belongs to the named module
 * {@code io.vidocq.jakartaee.huygens.core}, where a {@code META-INF/services} file
 * is ignored: the class-path lookup of the {@link java.util.ServiceLoader} silently
 * ignores the classes of named modules. The provider is therefore emitted as a
 * subclass of {@link TestThreadContextProvider} in a directory of its own, listed
 * in a {@code META-INF/services} file there, and loaded by a {@link URLClassLoader}
 * that the tests install as the thread context class loader. The subclass shares
 * the static state of {@link TestThreadContextProvider}, loaded by the test's own
 * loader.
 */
final class TestProviderFixtures {

    /** The emitted provider class, a subclass of {@link TestThreadContextProvider}. */
    static final String PROVIDER_CLASS = "fixture.huygens.TestThreadContextProvider";
    private static final String SERVICE = "jakarta.enterprise.concurrent.spi.ThreadContextProvider";

    private TestProviderFixtures() {
    }

    /** Writes the provider class and its {@code META-INF/services} file into {@code dir}. */
    static void writeProvider(Path dir) throws IOException {
        Path classFile = dir.resolve(PROVIDER_CLASS.replace('.', '/') + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, providerClass());
        Path services = dir.resolve("META-INF/services/" + SERVICE);
        Files.createDirectories(services.getParent());
        Files.writeString(services, PROVIDER_CLASS + "\n", StandardCharsets.UTF_8);
    }

    /** A loader of the emitted provider, the test's loader as its parent. */
    static URLClassLoader providerLoader(Path dir) throws IOException {
        return new URLClassLoader("huygens-test-providers", new URL[] {dir.toUri().toURL()},
                TestProviderFixtures.class.getClassLoader());
    }

    /** {@code public final class fixture.huygens.TestThreadContextProvider extends TestThreadContextProvider}. */
    private static byte[] providerClass() {
        ClassDesc superClass = ClassDesc.of(TestThreadContextProvider.class.getName());
        return ClassFile.of().build(ClassDesc.of(PROVIDER_CLASS), type -> type
                .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                .withSuperclass(superClass)
                .withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC,
                        code -> code.aload(0)
                                .invokespecial(superClass, ConstantDescs.INIT_NAME,
                                        MethodTypeDesc.of(ConstantDescs.CD_void))
                                .return_()));
    }
}

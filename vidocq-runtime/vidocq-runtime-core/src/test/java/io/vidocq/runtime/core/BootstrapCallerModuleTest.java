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
package io.vidocq.runtime.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.vidocq.runtime.core.report.Anomaly;
import io.vidocq.runtime.core.report.StartupAnomalies;
import io.vidocq.runtime.core.report.StartupRecorder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleExportInfo;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.constant.ModuleDesc;
import java.lang.constant.PackageDesc;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A test that starts Vidocq itself, {@code VidocqBootstrap.create()...start()} from a test class of the application
 * module, gives the runtime no application module: no {@code Vidocq.run}, no {@code vidocq.app.*} property, no
 * {@code -m}. The start checks then look at the module of the class that called {@code create()}, so that
 * {@code VIDOCQ-GEN-004} warns an IDE launch whose descriptor lacks the generated providers (BUG-20261221-55).
 */
class BootstrapCallerModuleTest {

    private static final String SERVICE = "java.lang.Runnable";
    private static final ClassDesc BOOTSTRAP = ClassDesc.of(VidocqBootstrap.class.getName());

    @Test
    @DisplayName("the start checks look at the module of an application class that called create()")
    void theCreatorModuleIsCheckedWhenNoApplicationModuleIsKnown(@TempDir Path dir) throws Throwable {
        assumeTrue(Vidocq.applicationModule() == null, "another test made the runtime know its application");
        Module app = application(dir);

        VidocqBootstrap bootstrap = (VidocqBootstrap) app.getClassLoader().loadClass("acme.app.Starter")
                .getMethod("create").invoke(null);

        assertSame(app, bootstrap.checkedApplicationModule());
    }

    @Test
    @DisplayName("VIDOCQ-GEN-004 names the creator module whose descriptor lacks its generated providers")
    void theUndeclaredProvidersOfTheCreatorModuleAreReported(@TempDir Path dir) throws Throwable {
        assumeTrue(Vidocq.applicationModule() == null, "another test made the runtime know its application");
        Module app = application(dir);
        VidocqBootstrap bootstrap = (VidocqBootstrap) app.getClassLoader().loadClass("acme.app.Starter")
                .getMethod("create").invoke(null);
        StartupRecorder recorder = new StartupRecorder();

        VidocqBootstrap.reportUndeclaredProviders(recorder, bootstrap.checkedApplicationModule());

        List<Anomaly> anomalies = recorder.anomalies();
        assertEquals(1, anomalies.size(), anomalies::toString);
        assertEquals(StartupAnomalies.UNDECLARED_PROVIDERS, anomalies.getFirst().code());
        assertTrue(anomalies.getFirst().message().contains("provides java.lang.Runnable with acme.app.Task$$Gen"),
                anomalies.getFirst().message());
    }

    @Test
    @DisplayName("a runtime module that calls create() is not taken for the application")
    void aRuntimeCallerIsNotTheApplication() {
        assumeTrue(Vidocq.applicationModule() == null, "another test made the runtime know its application");

        assertNull(VidocqBootstrap.create().checkedApplicationModule());
    }

    @Test
    @DisplayName("only a named module outside the runtime and the JDK can be the creator")
    void whichCallersCount() {
        assertNull(VidocqBootstrap.applicationCaller(null));
        assertNull(VidocqBootstrap.applicationCaller(getClass().getClassLoader().getUnnamedModule()));
        assertNull(VidocqBootstrap.applicationCaller(Object.class.getModule()));
        assertNull(VidocqBootstrap.applicationCaller(VidocqBootstrap.class.getModule()));
        assertNull(VidocqBootstrap.applicationCaller(System.Logger.class.getModule()));
    }

    /**
     * {@code acme.app}: {@code acme.app.Starter.create()} calls {@code VidocqBootstrap.create()}, and a services file
     * lists the generated {@code acme.app.Task$$Gen} its descriptor does not declare.
     */
    private static Module application(Path dir) throws Exception {
        assumeTrue(VidocqBootstrap.class.getModule().isNamed(), "the runtime runs on the module path");
        Path root = Files.createDirectories(dir.resolve("acme.app").resolve("acme/app")).getParent().getParent();
        Files.write(root.resolve("acme/app/Task$$Gen.class"), ClassFile.of().build(ClassDesc.of("acme.app.Task$$Gen"),
                cb -> cb.withFlags(ClassFile.ACC_PUBLIC).withInterfaceSymbols(ClassDesc.of(SERVICE))));
        Files.write(root.resolve("acme/app/Starter.class"), ClassFile.of().build(ClassDesc.of("acme.app.Starter"),
                cb -> cb.withFlags(ClassFile.ACC_PUBLIC)
                        .withMethodBody("create", MethodTypeDesc.of(ConstantDescs.CD_Object),
                                ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                                code -> code.invokestatic(BOOTSTRAP, "create", MethodTypeDesc.of(BOOTSTRAP))
                                        .areturn())));
        String runtime = VidocqBootstrap.class.getModule().getName();
        Files.write(root.resolve("module-info.class"), ClassFile.of().buildModule(
                ModuleAttribute.of(ModuleDesc.of("acme.app"), mb -> mb
                        .requires(ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null))
                        .requires(ModuleRequireInfo.of(ModuleDesc.of(runtime), 0, null))
                        .exports(ModuleExportInfo.of(PackageDesc.of("acme.app"), 0)))));
        Path services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.write(services.resolve(SERVICE), List.of("acme.app.Task$$Gen"));
        var parent = VidocqBootstrap.class.getModule().getLayer();
        var config = parent.configuration().resolve(ModuleFinder.of(root), ModuleFinder.of(), Set.of("acme.app"));
        var layer = parent.defineModulesWithOneLoader(config, VidocqBootstrap.class.getClassLoader());
        return layer.findModule("acme.app").orElseThrow();
    }
}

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
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Model;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code vidocq:module-provides} on a project: what it declares, what it says, and when it does nothing. */
class VidocqModuleProvidesMojoTest {

    private static final String SERVICE = "java.lang.Runnable";

    @TempDir
    Path dir;

    @TempDir
    Path dependency;

    private final List<String> infos = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    @Test
    void declaresTheProviderAndSaysSo() throws Exception {
        compiled();

        mojo("jar", false).execute();

        assertEquals(1, descriptor().provides().size());
        assertTrue(infos.getFirst().contains("declared in module-info.class the 1 service(s)"), infos.toString());
        assertTrue(infos.getFirst().contains(SERVICE + " with acme.shop.Task"), infos.toString());

        infos.clear();
        mojo("jar", false).execute();
        assertEquals(List.of(), infos, "a second run has nothing to say");
    }

    @Test
    void aServiceTheModuleDoesNotReadIsLeftOutWithAWarning() throws Exception {
        // BUG-20270101-52: a services file of an earlier build, for a service no module exports any more
        compiled();
        Files.writeString(dir.resolve("META-INF/services").resolve("gone.spi.Service"), "acme.shop.Task\n");
        Files.write(dependency.resolve("module-info.class"), ClassFile.of().buildModule(ModuleAttribute.of(
                ModuleDesc.of("acme.lib"), mb -> mb.requires(
                        ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)))));
        VidocqModuleProvidesMojo mojo = mojo("jar", false);
        Artifact library = new DefaultArtifact("acme", "lib", "1.0", "compile", "jar", "",
                new DefaultArtifactHandler("jar"));
        library.setFile(dependency.toFile());
        mojo.project.setArtifacts(Set.of(library));

        mojo.execute();

        assertEquals(List.of(SERVICE), descriptor().provides().stream().map(ModuleDescriptor.Provides::service)
                .toList());
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("META-INF/services/gone.spi.Service"), warnings.toString());
    }

    @Test
    void skipLeavesTheDescriptorAlone() throws Exception {
        compiled();

        mojo("jar", true).execute();

        assertEquals(0, descriptor().provides().size());
    }

    @Test
    void aPomProjectIsSkipped() throws Exception {
        compiled();

        mojo("pom", false).execute();

        assertEquals(0, descriptor().provides().size());
        assertTrue(infos.getFirst().contains("skipped"), infos.toString());
    }

    @Test
    void aDescriptorItCannotReadFailsTheBuild() throws Exception {
        compiled();
        Files.write(dir.resolve("module-info.class"), new byte[] {1, 2, 3});

        MojoExecutionException e = assertThrows(MojoExecutionException.class, () -> mojo("jar", false).execute());

        assertTrue(e.getMessage().contains("module-info.class"), e.getMessage());
    }

    private VidocqModuleProvidesMojo mojo(String packaging, boolean skip) {
        Model model = new Model();
        model.setArtifactId("shop");
        model.setPackaging(packaging);
        VidocqModuleProvidesMojo mojo = new VidocqModuleProvidesMojo();
        mojo.project = new MavenProject(model);
        mojo.outputDirectory = dir.toFile();
        mojo.skip = skip;
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                infos.add(content.toString());
            }

            @Override
            public void warn(CharSequence content) {
                warnings.add(content.toString());
            }
        });
        return mojo;
    }

    /** {@code acme.shop} with the class {@code acme.shop.Task}, listed as a {@link #SERVICE} provider. */
    private void compiled() throws IOException {
        Files.createDirectories(dir.resolve("acme/shop"));
        Files.write(dir.resolve("acme/shop/Task.class"), ClassFile.of().build(ClassDesc.of("acme.shop.Task"), _ -> { }));
        Files.write(dir.resolve("module-info.class"), ClassFile.of().buildModule(ModuleAttribute.of(
                ModuleDesc.of("acme.shop"), mb -> mb.requires(
                        ModuleRequireInfo.of(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)))));
        Files.createDirectories(dir.resolve("META-INF/services"));
        Files.writeString(dir.resolve("META-INF/services").resolve(SERVICE), "acme.shop.Task\n");
    }

    private ModuleDescriptor descriptor() throws IOException {
        return ModuleDescriptor.read(ByteBuffer.wrap(Files.readAllBytes(dir.resolve("module-info.class"))));
    }
}

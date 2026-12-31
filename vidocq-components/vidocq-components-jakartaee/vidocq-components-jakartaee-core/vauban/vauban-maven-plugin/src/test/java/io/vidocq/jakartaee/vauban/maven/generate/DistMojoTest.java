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
package io.vidocq.jakartaee.vauban.maven.generate;

import io.vidocq.jakartaee.vauban.sjar.SjarEncryptor;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.MavenProjectHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ModuleDesc;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the scripts of {@code vauban:dist} launch the application. */
class DistMojoTest {

    private static final String MODULE_INFO = "module-info.class";

    @TempDir
    Path tmp;

    @Test
    @DisplayName("an encrypted application is launched in the Vauban layer: no other loader reads its classes")
    void encryptedApplication() throws Exception {
        var jar = applicationJar();
        SjarEncryptor.encryptJar(jar, new SecretKeySpec(new byte[32], "AES"), "default");

        dist(jar);

        assertEquals("exec java $JAVA_OPTS -Xmx64m -p \"$APP_HOME/lib\" --add-modules ALL-MODULE-PATH "
                + "-m io.vidocq.jakartaee.vauban.classloader/io.vidocq.jakartaee.vauban.classloader.Launch com.acme.app/com.acme.app.Main "
                + "\"$@\"", lastLine("run.sh"));
        assertEquals("java %JAVA_OPTS% -Xmx64m -p \"%APP_HOME%\\lib\" --add-modules ALL-MODULE-PATH "
                + "-m io.vidocq.jakartaee.vauban.classloader/io.vidocq.jakartaee.vauban.classloader.Launch com.acme.app/com.acme.app.Main "
                + "%*", lastLine("run.cmd"));
    }

    @Test
    @DisplayName("any other application is launched on the class path")
    void clearApplication() throws Exception {
        dist(applicationJar());

        assertEquals("exec java $JAVA_OPTS -Xmx64m -cp \"$APP_HOME/lib/*\" com.acme.app.Main \"$@\"",
                lastLine("run.sh"));
        assertEquals("java %JAVA_OPTS% -Xmx64m -cp \"%APP_HOME%\\lib\\*\" com.acme.app.Main %*",
                lastLine("run.cmd"));
        assertTrue(Files.exists(tmp.resolve("app-1-dist.zip")));
    }

    private Path applicationJar() throws IOException {
        var jar = tmp.resolve("app-1.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(MODULE_INFO));
            out.write(ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of("com.acme.app"),
                    module -> module.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null))));
            out.closeEntry();
        }
        return jar;
    }

    private void dist(Path jar) throws Exception {
        var artifact = new DefaultArtifact("com.acme", "app", "1", null, "jar", null, new DefaultArtifactHandler("jar"));
        artifact.setFile(jar.toFile());
        var project = new MavenProject();
        project.setArtifactId("app");
        project.setVersion("1");
        project.setArtifact(artifact);
        project.setArtifacts(Set.of());
        var mojo = new DistMojo();
        set(mojo, "project", project);
        set(mojo, "projectHelper", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{MavenProjectHelper.class}, (_, _, _) -> null));
        set(mojo, "mainClass", "com.acme.app.Main");
        set(mojo, "scriptName", "run");
        set(mojo, "jvmArgs", "-Xmx64m");
        set(mojo, "buildDirectory", tmp.toFile());
        mojo.execute();
    }

    private String lastLine(String script) throws IOException {
        return Files.readAllLines(tmp.resolve("app-1/bin").resolve(script)).getLast();
    }

    private static void set(DistMojo mojo, String name, Object value) throws ReflectiveOperationException {
        var field = DistMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(mojo, value);
    }
}

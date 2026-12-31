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
package io.vidocq.jakartaee.vauban.sjar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.lang.constant.PackageDesc;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What an encrypted jar keeps in clear: exactly module-info.class, the exported packages and {@code META-INF/},
 * never a resource at the root of the jar. A multi-release jar is refused, as its versioned classes would stay in
 * clear under {@code META-INF/versions/}.
 */
class SjarClearEntriesTest {

    private static final String ROOT_RESOURCE = "application.properties";
    private static final byte[] ROOT_CONTENT = "db.password=s3cr3t-root\n".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tempDir;

    @Test
    void aRootResourceIsEncryptedAndTheReaderServesItDecrypted() throws Exception {
        var key = SjarKeyProvider.generateKey();
        var jarPath = buildJar(Map.of());
        SjarEncryptor.encryptJar(jarPath, key, "k");

        try (var jar = new JarFile(jarPath.toFile())) {
            assertNull(jar.getEntry(ROOT_RESOURCE), "the root resource stayed in clear");
            for (var entry : jar.stream().toList()) {
                try (var is = jar.getInputStream(entry)) {
                    var raw = new String(is.readAllBytes(), StandardCharsets.ISO_8859_1);
                    assertFalse(raw.contains("s3cr3t-root"), "the root resource content is readable in " + entry);
                }
            }
        }

        try (var reader = new SjarArchiveReader(jarPath, SjarKeyProvider.withKey(key))) {
            assertArrayEquals(ROOT_CONTENT, reader.readResource(ROOT_RESOURCE).orElseThrow());
            var loader = new SjarClassLoader(reader, getClass().getClassLoader());
            try (var is = loader.getResourceAsStream(ROOT_RESOURCE)) {
                assertNotNull(is);
                assertArrayEquals(ROOT_CONTENT, is.readAllBytes());
            }
            // module-info.class stays clear and readable
            assertTrue(reader.moduleInfo().isPresent());
        }
    }

    @Test
    void theClearEntriesAreExactlyModuleInfoTheExportedPackageAndMetaInf() throws Exception {
        var key = SjarKeyProvider.generateKey();
        var jarPath = buildJar(Map.of());
        SjarEncryptor.encryptJar(jarPath, key, "k");

        var clear = new TreeSet<String>();
        try (var jar = new JarFile(jarPath.toFile())) {
            jar.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName)
                    .filter(name -> !name.startsWith(SjarMetadata.BLOB_DIR))
                    .forEach(clear::add);
        }
        assertEquals(new TreeSet<>(Set.of(
                JarFile.MANIFEST_NAME,
                "module-info.class",
                "com/example/api/Service.class",
                "META-INF/vauban-beans.list",
                "META-INF/services/com.example.api.Service",
                SjarHeader.HEADER_ENTRY,
                SjarMetadata.INDEX_ENTRY)), clear);
    }

    @Test
    void aMultiReleaseJarIsRefusedAndLeftUntouched() throws Exception {
        var key = SjarKeyProvider.generateKey();
        var jarPath = buildJar(Map.of("META-INF/versions/21/com/example/internal/Secret.class",
                realClass("com/example/internal/Secret")));
        var before = Files.readAllBytes(jarPath);

        var refused = assertThrows(IllegalArgumentException.class,
                () -> SjarEncryptor.encryptJar(jarPath, key, "k"));
        assertTrue(refused.getMessage().contains("META-INF/versions/"), refused.getMessage());
        assertArrayEquals(before, Files.readAllBytes(jarPath));
        try (var files = Files.list(tempDir)) {
            assertEquals(1, files.count(), "a temporary file stayed next to the jar");
        }
    }

    private Path buildJar(Map<String, byte[]> extra) throws Exception {
        var jarPath = tempDir.resolve("app.jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        try (var jos = new JarOutputStream(Files.newOutputStream(jarPath), manifest)) {
            put(jos, "module-info.class", ClassFile.of().buildModule(
                    ModuleAttribute.of(ModuleDesc.of("com.example"), mb -> {
                        mb.requires(ModuleDesc.of("java.base"), 0, null);
                        mb.exports(PackageDesc.ofInternalName("com/example/api"), 0);
                    }),
                    mb -> {}));
            put(jos, "com/example/api/Service.class", realClass("com/example/api/Service"));
            put(jos, "com/example/internal/Secret.class", realClass("com/example/internal/Secret"));
            put(jos, ROOT_RESOURCE, ROOT_CONTENT);
            put(jos, "META-INF/vauban-beans.list", "com.example.internal.Secret\n".getBytes(StandardCharsets.UTF_8));
            put(jos, "META-INF/services/com.example.api.Service",
                    "com.example.internal.Secret\n".getBytes(StandardCharsets.UTF_8));
            for (var e : extra.entrySet()) {
                put(jos, e.getKey(), e.getValue());
            }
        }
        return jarPath;
    }

    private static void put(JarOutputStream jos, String name, byte[] bytes) throws Exception {
        jos.putNextEntry(new JarEntry(name));
        jos.write(bytes);
        jos.closeEntry();
    }

    private static byte[] realClass(String internalName) {
        return ClassFile.of().build(ClassDesc.ofInternalName(internalName), cb -> {});
    }
}

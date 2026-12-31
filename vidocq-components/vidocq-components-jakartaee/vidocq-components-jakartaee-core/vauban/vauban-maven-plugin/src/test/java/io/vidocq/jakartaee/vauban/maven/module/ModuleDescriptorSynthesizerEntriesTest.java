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
package io.vidocq.jakartaee.vauban.maven.module;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Entries a synthesized descriptor leaves out, a requirement on the module itself, and the result's value semantics. */
class ModuleDescriptorSynthesizerEntriesTest {

    private static final String MODULE = "com.acme.lib";
    private static final Set<String> LEGAL_PACKAGES = Set.of("com.acme.lib", "com.acme.lib.v9");

    @TempDir
    Path tmp;

    private static byte[] classReferencing(String fqn, ClassDesc referenced) {
        return ClassFile.of().build(ClassDesc.of(fqn), clb -> clb.withMethodBody("use",
                MethodTypeDesc.of(ConstantDescs.CD_void, referenced), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                CodeBuilder::return_));
    }

    private static Path jar(Path file, Manifest manifest, Map<String, byte[]> entries) throws IOException {
        try (var out = manifest == null ? new JarOutputStream(Files.newOutputStream(file))
                : new JarOutputStream(Files.newOutputStream(file), manifest)) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return file;
    }

    private ModuleDescriptorSynthesizer.Result synthesize() throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Automatic-Module-Name", MODULE);
        var twin = jar(tmp.resolve("twin.jar"), manifest,
                Map.of("com/twin/Thing.class", classReferencing("com.twin.Thing", ConstantDescs.CD_Object)));
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("com/acme/lib/", new byte[0]);
        entries.put("com/acme/lib/Service.class", classReferencing("com.acme.lib.Service", ClassDesc.of("com.twin.Thing")));
        entries.put("com/acme/lib/data/values.txt", "x".getBytes(StandardCharsets.UTF_8));
        entries.put("root.txt", "x".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/notes.txt", "x".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/services/", new byte[0]);
        entries.put("META-INF/services/nested/com.acme.lib.Spi", "com.acme.lib.Service".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/services/com.acme.lib.Spi", "com.other.Impl\n".getBytes(StandardCharsets.UTF_8));
        var lib = jar(tmp.resolve("lib.jar"), null, entries);
        return ModuleDescriptorSynthesizer.synthesize(
                new ModuleDescriptorSynthesizer.Request(lib, MODULE, true, List.of(lib, twin), Set.of()));
    }

    @Test
    void onlyClassAndResourcePackagesAndContainedProvidersAreDescribed() throws IOException {
        var descriptor = synthesize().descriptor();

        assertEquals(Set.of("com.acme.lib", "com.acme.lib.data"), descriptor.packages());
        assertEquals(Set.of(), descriptor.provides(), "a service whose providers the jar does not hold is left out");
        assertEquals(Set.of("java.base"), descriptor.requires().stream().map(ModuleDescriptor.Requires::name)
                .collect(java.util.stream.Collectors.toSet()), "a package of a module of the same name is no requirement");
    }

    @Test
    void aProviderTheJarDoesNotHoldIsNoted() throws IOException {
        assertTrue(synthesize().notes().contains("WARN META-INF/services/com.acme.lib.Spi lists com.other.Impl,"
                + " which this jar does not contain: left out of the module descriptor"));
    }

    /**
     * A jar holding {@code com.acme.lib.Service}, a multi-release variant in {@code com.acme.lib.v9}, and
     * {@code extra}: what a test adds, one odd name at a time, so that each odd name fails the test on its own.
     */
    private ModuleDescriptorSynthesizer.Result synthesizeWith(Map<String, String> extra) throws IOException {
        byte[] service = classReferencing("com.acme.lib.Service", ConstantDescs.CD_Object);
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("com/acme/lib/Service.class", service);
        entries.put("META-INF/versions/9/com/acme/lib/v9/Nine.class", service);
        extra.forEach((name, body) -> entries.put(name,
                name.endsWith(".class") ? service : body.getBytes(StandardCharsets.UTF_8)));
        var lib = jar(tmp.resolve("odd.jar"), null, entries);
        return ModuleDescriptorSynthesizer.synthesize(
                new ModuleDescriptorSynthesizer.Request(lib, MODULE, false, List.of(lib), Set.of()));
    }

    /**
     * Directories a class sits in whose names are no legal package name, multi-release variants and base alike. A
     * jar's entry names are its own, and the module system reads back a descriptor naming such a package without
     * complaint, so the synthesizer is the one that has to keep it out.
     */
    static List<String> illegalClassDirectories() {
        return List.of(
                "META-INF/versions/9/com/acme/bad\nline/",
                "META-INF/versions/9/com/acme/bell\u0007/",
                "META-INF/versions/9/com/acme/esc\u001bseq/",
                "META-INF/versions/9/com/acme//empty/",
                "META-INF/versions/9/com/acme/9digit/",
                "META-INF/versions/9/com/acme/int/",
                "META-INF/versions/9/com/acme/_/",
                "META-INF/versions/9/com/acme.v2/",
                "com/acme/top\nline/",
                "com/acme/class/",
                "com/acme/true/",
                "com/acme.v2/",
                "1bad/");
    }

    @ParameterizedTest
    @MethodSource("illegalClassDirectories")
    void aClassDirectoryWhoseNameIsNoLegalPackageNameStaysOutOfTheDescriptor(String directory) throws IOException {
        var result = synthesizeWith(Map.of(directory + "X.class", ""));

        assertEquals(LEGAL_PACKAGES, result.descriptor().packages());
        assertEquals(LEGAL_PACKAGES, result.descriptor().exports().stream()
                .map(ModuleDescriptor.Exports::source).collect(java.util.stream.Collectors.toSet()));
        assertEquals(LEGAL_PACKAGES, result.descriptor().opens().stream()
                .map(ModuleDescriptor.Opens::source).collect(java.util.stream.Collectors.toSet()));
        assertTrue(result.notes().contains("WARN odd.jar: class directory " + directory
                + " is no legal package name, left out of the module descriptor"), result.notes()::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"com/acme/lib/esc\u001bdata/", "com/acme/res.v2/"})
    void aResourceDirectoryWhoseNameIsNoLegalPackageNameStaysOutOfTheDescriptor(String directory)
            throws IOException {
        assertEquals(LEGAL_PACKAGES, synthesizeWith(Map.of(directory + "values.txt", "x")).descriptor().packages());
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.acme.lib.Bad\u001bName", "com.acme.v2.X"})
    void aProviderWhoseClassTheJarCannotHoldInAPackageStaysOutOfTheDescriptor(String provider) throws IOException {
        var result = synthesizeWith(Map.of("com/acme.v2/X.class", "",
                "META-INF/services/com.acme.lib.Spi", "com.acme.lib.Service\n" + provider + "\n"));

        assertEquals(1, result.descriptor().provides().size(), result.descriptor()::toString);
        var provides = result.descriptor().provides().iterator().next();
        assertEquals("com.acme.lib.Spi", provides.service());
        assertEquals(List.of("com.acme.lib.Service"), provides.providers());
    }

    @Test
    void aProviderWhoseNameIsNoLegalClassNameIsWarnedAbout() throws IOException {
        var notes = synthesizeWith(Map.of("META-INF/services/com.acme.lib.Spi",
                "com.acme.lib.Service\ncom.acme.lib.Bad\u001bName\n")).notes();

        assertTrue(notes.contains("WARN META-INF/services/com.acme.lib.Spi lists com.acme.lib.Bad\u001bName,"
                + " which is no legal class name: left out of the module descriptor"), notes::toString);
    }

    @Test
    void aServiceFileWhoseNameIsNoLegalClassNameStaysOutOfTheDescriptor() throws IOException {
        var result = synthesizeWith(Map.of("META-INF/services/com.acme.lib.Sp\u001bi", "com.acme.lib.Service\n"));

        assertEquals(Set.of(), result.descriptor().provides());
        assertTrue(result.notes().contains("WARN odd.jar: META-INF/services/com.acme.lib.Sp\u001bi names no legal"
                + " class: left out of the module descriptor"), result.notes()::toString);
    }

    @Test
    void aJarWhoseClassesAllSitInIllegalDirectoriesCannotBeModularized() throws IOException {
        var lib = jar(tmp.resolve("only-odd.jar"), null, Map.of("com/acme/int/X.class",
                classReferencing("com.acme.lib.Service", ConstantDescs.CD_Object)));

        var e = assertThrows(IOException.class, () -> ModuleDescriptorSynthesizer
                .synthesize(new ModuleDescriptorSynthesizer.Request(lib, MODULE, true, List.of(lib), Set.of())));
        assertTrue(e.getMessage().startsWith("cannot modularize only-odd.jar"), e.getMessage());
    }

    @Test
    void aResultIsComparedByItsContent() throws IOException {
        var result = synthesize();
        var same = new ModuleDescriptorSynthesizer.Result(result.moduleInfo().clone(), result.descriptor(),
                result.notes());

        assertEquals(result, same);
        assertEquals(result.hashCode(), same.hashCode());
        assertTrue(result.toString().startsWith("Result[moduleInfo=["), result.toString());
        assertTrue(result.toString().endsWith(", notes=" + result.notes() + "]"), result.toString());
        assertNotEquals(result, new ModuleDescriptorSynthesizer.Result(new byte[] {1}, result.descriptor(),
                result.notes()));
        assertNotEquals(result, new ModuleDescriptorSynthesizer.Result(result.moduleInfo(),
                ModuleDescriptor.newModule("other").build(), result.notes()));
        assertNotEquals(result, new ModuleDescriptorSynthesizer.Result(result.moduleInfo(), result.descriptor(),
                List.of("another note")));
        assertNotEquals(result, (Object) "Result");
    }
}

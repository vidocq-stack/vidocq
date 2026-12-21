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

import io.vidocq.runtime.maven.depgen.ModuleDescriptorAugmenter;

import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Declares in the compiled {@code module-info.class} of a project the providers its {@code META-INF/services} files
 * list for classes of the module: those the annotation processors generate (Vauban's {@code _VaubanComponents},
 * Cassini's routes and adapters, Champollion's bindings, ...). A named module on the module path is asked for its
 * providers through its descriptor only, so a provider listed in a services file alone is not found there: in a test
 * or an IDE launch, outside the application layer the runtime builds, each brick then falls back to reflection, which
 * needs the application to {@code opens} its packages (BUG-20261221-52). The source descriptor is left alone.
 */
final class ApplicationProvides {

    static final String DESCRIPTOR = "module-info.class";
    static final String SERVICES = "META-INF/services";

    private ApplicationProvides() {}

    /**
     * Adds to {@code classesDir/module-info.class} each provider of its services files whose class is in
     * {@code classesDir}, merged into an existing {@code provides} of the same service. Nothing to add leaves the
     * file untouched, so a second run changes nothing.
     *
     * @return the directives added, one {@code service with provider, ...} each, in service order; empty when the
     *         directory has no descriptor, no services files, or nothing the descriptor lacks
     */
    static List<String> declare(Path classesDir) throws IOException {
        Path descriptor = classesDir.resolve(DESCRIPTOR);
        Path services = classesDir.resolve(SERVICES);
        if (!Files.isRegularFile(descriptor) || !Files.isDirectory(services)) {
            return List.of();
        }
        Map<String, List<String>> listed = listedProviders(classesDir, services);
        byte[] before = Files.readAllBytes(descriptor);
        byte[] after = ModuleDescriptorAugmenter.augment(before, listed, Set.of());
        if (Arrays.equals(after, before)) {
            return List.of();
        }
        List<String> added = added(read(before), read(after));
        Files.write(descriptor, after);
        return added;
    }

    /** Service binary name to the providers its file lists that are classes of {@code classesDir}, in file order. */
    private static Map<String, List<String>> listedProviders(Path classesDir, Path services) throws IOException {
        Map<String, List<String>> listed = new TreeMap<>();
        List<Path> files;
        try (Stream<Path> entries = Files.list(services)) {
            files = entries.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path file : files) {
            Set<String> own = new LinkedHashSet<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String provider = withoutComment(line);
                if (!provider.isEmpty() && Files.isRegularFile(classesDir.resolve(provider.replace('.', '/') + ".class"))) {
                    own.add(provider);
                }
            }
            if (!own.isEmpty()) {
                listed.put(file.getFileName().toString(), List.copyOf(own));
            }
        }
        return listed;
    }

    /** A line of a services file without its {@code #} comment and blanks: a provider's binary name, or empty. */
    private static String withoutComment(String line) {
        int hash = line.indexOf('#');
        return (hash < 0 ? line : line.substring(0, hash)).strip();
    }

    private static ModuleDescriptor read(byte[] descriptor) {
        return ModuleDescriptor.read(ByteBuffer.wrap(descriptor));
    }

    private static List<String> added(ModuleDescriptor before, ModuleDescriptor after) {
        Map<String, List<String>> had = new TreeMap<>();
        before.provides().forEach(p -> had.put(p.service(), p.providers()));
        List<String> added = new ArrayList<>();
        after.provides().stream().sorted((a, b) -> a.service().compareTo(b.service())).forEach(p -> {
            List<String> fresh = p.providers().stream()
                    .filter(provider -> !had.getOrDefault(p.service(), List.of()).contains(provider)).toList();
            if (!fresh.isEmpty()) {
                added.add(p.service() + " with " + String.join(", ", fresh));
            }
        });
        return added;
    }
}

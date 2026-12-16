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
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.regex.Pattern;

/**
 * Resource directories several staged jars hold. To the module system such a directory is a package of each jar, a
 * split package: no descriptor can declare it and {@code jlink} refuses the jars. Vaadin's {@code flow-server} and
 * {@code flow-react} both ship files under {@code com/vaadin/flow/server/frontend/} (vauban#163, vidocq#256).
 *
 * <p>{@code vidocq:jlink} names them before running {@code jlink}, or, with {@code vidocq.jlink.mergeSharedResources},
 * moves their files into one jar of the stage: the one with classes in that package, else the one holding most files
 * there. Only the staged copies change, never {@code target/vauban-modularized} nor the jars {@code vidocq:package}
 * ships, and code never moves: a package with classes in several jars is a split this class does not handle.
 */
final class SharedResources {

    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/");
    private static final String CLASS_SUFFIX = ".class";
    private static final Pattern SIGNATURE = Pattern.compile("META-INF/[^/]+\\.(SF|RSA|DSA|EC)");

    /** The illegal class directories of one jar named in the build log; the others are counted. */
    static final int MAX_WARNINGS_PER_JAR = 10;
    private static final String PREFIX = "vidocq:jlink: ";
    private static final String LEFT_OUT = ", left out of the split package check";

    /** A resource directory, as {@code a/b/}, and the file names of the staged jars holding it, both sorted. */
    record Shared(String directory, List<String> jars) {}

    private SharedResources() {}

    /** The resource directories several jars of {@code stage} hold, at most one of them with classes there. */
    static List<Shared> find(Path stage) throws IOException {
        return find(stage, warning -> { });
    }

    /**
     * {@link #find(Path)}, telling {@code warn} about each directory of a jar that holds classes and whose name is
     * no legal package name: no module counts it as a package, so it is left out.
     */
    static List<Shared> find(Path stage, Consumer<String> warn) throws IOException {
        Map<String, Set<String>> holders = new TreeMap<>();
        Map<String, Set<String>> withClasses = new TreeMap<>();
        for (Path jar : jars(stage)) {
            readHolders(jar, holders, withClasses, warn);
        }
        List<Shared> shared = new ArrayList<>();
        holders.forEach((dir, jars) -> {
            if (jars.size() > 1 && withClasses.getOrDefault(dir, Set.of()).size() <= 1) {
                shared.add(new Shared(dir, List.copyOf(jars)));
            }
        });
        return shared;
    }

    /** Records the package directories of {@code jar} in {@code holders} and {@code withClasses}. */
    private static void readHolders(Path jar, Map<String, Set<String>> holders,
                                    Map<String, Set<String>> withClasses, Consumer<String> warn) throws IOException {
        String name = jar.getFileName().toString();
        Set<String> illegal = new TreeSet<>();
        try (JarFile in = new JarFile(jar.toFile())) {
            for (JarEntry entry : Collections.list(in.entries())) {
                String dir = rawDirectoryOf(entry);
                boolean isClass = entry.getName().endsWith(CLASS_SUFFIX);
                if (dir != null && isPackage(dir)) {
                    holders.computeIfAbsent(dir, d -> new TreeSet<>()).add(name);
                    if (isClass) {
                        withClasses.computeIfAbsent(dir, d -> new TreeSet<>()).add(name);
                    }
                } else if (dir != null && isClass) {
                    illegal.add(dir);
                }
            }
        }
        warnIllegal(EntryNames.quote(name), illegal, warn);
    }

    /** One warning per illegal class directory of a jar, at most {@link #MAX_WARNINGS_PER_JAR}, then a count. */
    private static void warnIllegal(String jar, Set<String> illegal, Consumer<String> warn) {
        illegal.stream().limit(MAX_WARNINGS_PER_JAR).forEach(dir -> warn.accept(PREFIX + jar
                + ": class directory " + EntryNames.quote(dir) + " is no legal package name" + LEFT_OUT));
        if (illegal.size() > MAX_WARNINGS_PER_JAR) {
            warn.accept(PREFIX + jar + ": and " + (illegal.size() - MAX_WARNINGS_PER_JAR)
                    + " more class directories with no legal package name" + LEFT_OUT);
        }
    }

    /** The one-line failure {@code vidocq:jlink} raises without the merge flag. */
    static String failureMessage(List<Shared> shared) {
        List<String> parts = new ArrayList<>();
        for (Shared s : shared) {
            List<String> jars = s.jars();
            List<String> quoted = jars.stream().map(EntryNames::quote).toList();
            String names = String.join(", ", quoted.subList(0, quoted.size() - 1)) + " and " + quoted.getLast();
            parts.add(names + (jars.size() == 2 ? " both hold " : " all hold ") + EntryNames.quote(s.directory()));
        }
        return PREFIX + String.join("; ", parts) + " (a split package, jlink refuses it)."
                + " Set vidocq.jlink.mergeSharedResources=true to move those files into one module of the image,"
                + " or see vidocq#256.";
    }

    /**
     * Moves the files of each shared directory into one jar of {@code stage} and adds the package to that jar's
     * {@code ModulePackages}.
     *
     * @return one line per merged directory, for the build log
     * @throws IOException when two jars hold one path with different contents, or a jar losing the files declares the
     *                     package: no merge keeps everything
     */
    static List<String> merge(Path stage, List<Shared> shared) throws IOException {
        List<String> log = new ArrayList<>();
        for (Shared s : shared) {
            log.add(mergeDirectory(stage, s));
        }
        return log;
    }

    /** Merges one shared directory, see {@link #merge(Path, List)}; the line for the build log. */
    private static String mergeDirectory(Path stage, Shared s) throws IOException {
        Map<String, Map<String, byte[]>> files = new TreeMap<>();
        String owner = null;
        for (String jar : s.jars()) {
            Map<String, byte[]> own = new TreeMap<>();
            if (readDirectory(stage.resolve(jar), s.directory(), own)) {
                owner = jar;
            }
            files.put(jar, own);
        }
        if (owner == null) {
            owner = s.jars().stream()
                    .max((a, b) -> files.get(a).size() != files.get(b).size()
                            ? Integer.compare(files.get(a).size(), files.get(b).size()) : b.compareTo(a))
                    .orElseThrow();
        }
        String pkg = s.directory().substring(0, s.directory().length() - 1).replace('/', '.');
        Map<String, byte[]> moved = new LinkedHashMap<>();
        Map<String, String> from = new TreeMap<>(); // path → the donor its moved copy comes from
        List<String> donors = new ArrayList<>();
        for (String jar : s.jars()) {
            if (!jar.equals(owner)) {
                if (declares(stage.resolve(jar), pkg)) {
                    throw new IOException(PREFIX + "cannot merge " + EntryNames.quote(s.directory()) + " into "
                            + EntryNames.quote(owner) + ": " + EntryNames.quote(jar) + " declares the package "
                            + EntryNames.quote(pkg));
                }
                donors.add(jar);
                collectMoved(s.directory(), jar, files.get(jar), owner, files.get(owner), moved, from);
                rewrite(stage.resolve(jar), files.get(jar).keySet(), Map.of(), null);
            }
        }
        rewrite(stage.resolve(owner), Set.of(), moved, pkg);
        int count = moved.size();
        // The clause after the colon settles the warning vauban:modularize prints about the same directory.
        return "merged " + EntryNames.quote(s.directory()) + " into " + EntryNames.quote(owner) + " (" + count
                + (count == 1 ? " file" : " files") + " from "
                + String.join(", ", donors.stream().map(EntryNames::quote).toList())
                + "): one module holds the directory now, jlink accepts these jars";
    }

    /**
     * Reads the files of {@code jar} directly in {@code directory}, its class files excepted, into {@code own}.
     *
     * @return whether the directory holds class files in that jar
     */
    private static boolean readDirectory(Path jar, String directory, Map<String, byte[]> own) throws IOException {
        boolean classes = false;
        try (JarFile in = new JarFile(jar.toFile())) {
            for (JarEntry entry : Collections.list(in.entries())) {
                if (!directory.equals(directoryOf(entry))) {
                    continue;
                }
                if (entry.getName().endsWith(CLASS_SUFFIX)) {
                    classes = true;
                } else {
                    try (InputStream is = in.getInputStream(entry)) {
                        own.put(entry.getName(), is.readAllBytes());
                    }
                }
            }
        }
        return classes;
    }

    /**
     * Adds to {@code moved} the files of donor {@code jar} that neither the owner nor an earlier donor holds,
     * recording in {@code from} where each comes from.
     *
     * @throws IOException when the owner or an earlier donor holds one of them with different contents
     */
    private static void collectMoved(String directory, String jar, Map<String, byte[]> donorFiles, String owner,
                                     Map<String, byte[]> ownerFiles, Map<String, byte[]> moved,
                                     Map<String, String> from) throws IOException {
        for (var e : donorFiles.entrySet()) {
            byte[] there = ownerFiles.containsKey(e.getKey()) ? ownerFiles.get(e.getKey()) : moved.get(e.getKey());
            if (there != null && !Arrays.equals(there, e.getValue())) {
                String other = moved.containsKey(e.getKey()) ? from.get(e.getKey()) : owner;
                throw new IOException(PREFIX + "cannot merge " + EntryNames.quote(directory) + ": "
                        + EntryNames.quote(e.getKey()) + " differs between " + EntryNames.quote(jar) + " and "
                        + EntryNames.quote(other));
            }
            if (there == null) {
                moved.put(e.getKey(), e.getValue());
                from.put(e.getKey(), jar);
            }
        }
    }

    private static List<Path> jars(Path stage) throws IOException {
        try (var files = Files.list(stage)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".jar")).sorted().toList();
        }
    }

    /**
     * The directory {@code entry} sits in, as {@code a/b/}, when jlink counts it as a package: outside
     * {@code META-INF} (a versioned class counts for its base directory), with a legal package name. Else
     * {@code null}.
     */
    private static String directoryOf(JarEntry entry) {
        String dir = rawDirectoryOf(entry);
        return dir != null && isPackage(dir) ? dir : null;
    }

    /** Whether the directory {@code a/b/} names a package, each segment checked before the slashes become dots. */
    private static boolean isPackage(String dir) {
        return EntryNames.packageOfDirectory(dir.substring(0, dir.length() - 1)) != null;
    }

    /** {@link #directoryOf(JarEntry)}, whatever the directory's name. */
    private static String rawDirectoryOf(JarEntry entry) {
        String name = entry.getName();
        if (entry.isDirectory()) {
            return null;
        }
        var versioned = VERSIONED.matcher(name);
        if (versioned.lookingAt()) {
            if (!name.endsWith(CLASS_SUFFIX)) {
                return null;
            }
            name = name.substring(versioned.end());
        } else if (name.startsWith("META-INF/")) {
            return null;
        }
        if (name.endsWith("module-info.class")) {
            return null;
        }
        int slash = name.lastIndexOf('/');
        return slash <= 0 ? null : name.substring(0, slash + 1);
    }

    /** Whether a descriptor of {@code jar} lists {@code pkg} in its {@code ModulePackages}. */
    private static boolean declares(Path jar, String pkg) throws IOException {
        try (JarFile in = new JarFile(jar.toFile())) {
            for (JarEntry entry : Collections.list(in.entries())) {
                if (isDescriptor(entry.getName())) {
                    try (InputStream is = in.getInputStream(entry)) {
                        var listed = ClassFile.of().parse(is.readAllBytes()).findAttribute(Attributes.modulePackages());
                        if (listed.isPresent() && listed.get().packages().stream()
                                .anyMatch(p -> p.name().stringValue().replace('/', '.').equals(pkg))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean isDescriptor(String name) {
        return name.equals("module-info.class")
                || (VERSIONED.matcher(name).lookingAt() && name.endsWith("/module-info.class"));
    }

    /**
     * Rewrites {@code jar} without {@code removed}, with {@code added}, and with {@code pkg} added to its descriptors
     * when not {@code null}. Signature files go: the content no longer matches them.
     */
    private static void rewrite(Path jar, Set<String> removed, Map<String, byte[]> added, String pkg)
            throws IOException {
        Path tmp = StagedFiles.temporarySibling(jar);
        try (JarFile in = new JarFile(jar.toFile());
             JarOutputStream out = new JarOutputStream(Files.newOutputStream(tmp))) {
            for (JarEntry entry : Collections.list(in.entries())) {
                String name = entry.getName();
                if (removed.contains(name) || SIGNATURE.matcher(name).matches()) {
                    continue;
                }
                byte[] bytes;
                try (InputStream is = in.getInputStream(entry)) {
                    bytes = is.readAllBytes();
                }
                if (pkg != null && isDescriptor(name)) {
                    bytes = ModuleDescriptorAugmenter.augment(bytes, Map.of(), Set.of(), Set.of(pkg));
                }
                out.putNextEntry(new JarEntry(name));
                out.write(bytes);
                out.closeEntry();
            }
            for (var e : added.entrySet()) {
                out.putNextEntry(new JarEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
        Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
    }
}

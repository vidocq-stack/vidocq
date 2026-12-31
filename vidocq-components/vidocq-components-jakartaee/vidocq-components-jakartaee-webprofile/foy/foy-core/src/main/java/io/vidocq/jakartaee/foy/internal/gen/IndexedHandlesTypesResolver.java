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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.internal.boot.HandlesTypesResolver;
import io.vidocq.jakartaee.foy.internal.webxml.Fragment;
import jakarta.servlet.ServletContainerInitializer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.zip.ZipFile;

/**
 * Resolves the class set passed to a {@link ServletContainerInitializer} (§8.2.4) from the
 * build-time class index ({@code META-INF/foy/class-index.list}, one line per class:
 * {@code binaryName|supertypes|annotations}, all binary names).
 *
 * <p>A class matches when one of its supertypes or type-level annotations is among the
 * initializer's {@code @HandlesTypes}; the handled types themselves are excluded. As
 * {@link ServletContainerInitializer#onStartup} specifies, the result is {@code null} when the
 * initializer has no {@code @HandlesTypes} or when no class matches. The index is read lazily,
 * once per resolver instance, together with the optional class-bytes scan of the jars that ship
 * no index.
 *
 * <p>The indexes are those the loader shows, and the index at the location of each module of the
 * boot layer the loader loads: a module patched with {@code --patch-module} shows the loader the
 * patch's index only, as on the module path in a Surefire run, where the test output is patched
 * into the application's module.</p>
 */
public final class IndexedHandlesTypesResolver implements HandlesTypesResolver {

    private static final System.Logger LOG = System.getLogger(IndexedHandlesTypesResolver.class.getName());
    private static final String INDEX_RESOURCE = "META-INF/foy/class-index.list";

    private record IndexEntry(String name, Set<String> related) {}

    private final WebComponentRegistry registry;
    private final ClassLoader loader;
    private final Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner;
    private final boolean useIndex;
    private final Set<String> excludedRoots;
    private final List<ModuleLayer> layers;
    /** Not a monitor: the class indexes are read under it. */
    private final ReentrantLock reading = new ReentrantLock();
    private volatile List<IndexEntry> entries;

    /** Class index only. */
    public IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader) {
        this(registry, loader, List.of());
    }

    /**
     * Class index, plus a {@link ClassFileHandlesTypesScanner class-bytes scan} of the
     * {@code scanRoots} (jars and directories); a root that ships a class index is left to it.
     */
    public IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader, List<Path> scanRoots) {
        this(registry, loader, scanRoots, Set.of());
    }

    /**
     * As {@link #IndexedHandlesTypesResolver(WebComponentRegistry, ClassLoader, List)}, ignoring
     * the class indexes of the {@code excludedRoots} (jars or directories, compared by
     * {@link Fragment#sourceKey}): the roots an absolute ordering excludes (§8.2.2) contribute no
     * class. They must also be absent from {@code scanRoots}.
     */
    public IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader, List<Path> scanRoots,
                                       Set<URL> excludedRoots) {
        this(registry, loader, scanRoots.isEmpty() ? List::of
                : () -> ClassFileHandlesTypesScanner.scan(scanRoots, loader), true, excludedRoots);
    }

    /** Class index, plus entries from an arbitrary scan, run once at the first resolution. */
    public IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader,
                                       Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner) {
        this(registry, loader, scanner, true, Set.of());
    }

    /**
     * As {@link #IndexedHandlesTypesResolver(WebComponentRegistry, ClassLoader, Supplier)}, the modules whose class
     * index is also read at their location being those of {@code layers} instead of the boot layer's.
     */
    IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader,
                                Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner, List<ModuleLayer> layers) {
        this(registry, loader, scanner, true, Set.of(), layers);
    }

    /**
     * Resolution over the entries of {@code scanner} alone: the loader-wide class indexes are not
     * merged. For a deployment that must see its own classes only.
     */
    public static IndexedHandlesTypesResolver scanOnly(WebComponentRegistry registry, ClassLoader loader,
                                                      Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner) {
        return new IndexedHandlesTypesResolver(registry, loader, scanner, false, Set.of());
    }

    private IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader,
                                        Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner,
                                        boolean useIndex, Set<URL> excludedRoots) {
        this(registry, loader, scanner, useIndex, excludedRoots, List.of(ModuleLayer.boot()));
    }

    private IndexedHandlesTypesResolver(WebComponentRegistry registry, ClassLoader loader,
                                        Supplier<List<ClassFileHandlesTypesScanner.Entry>> scanner,
                                        boolean useIndex, Set<URL> excludedRoots, List<ModuleLayer> layers) {
        this.useIndex = useIndex;
        Set<String> keys = new HashSet<>();
        for (URL root : excludedRoots) keys.add(Fragment.sourceKey(root));
        this.excludedRoots = Set.copyOf(keys);
        this.registry = Objects.requireNonNull(registry, "registry");
        this.loader = Objects.requireNonNull(loader, "loader");
        this.scanner = Objects.requireNonNull(scanner, "scanner");
        this.layers = List.copyOf(layers);
    }

    @Override
    public Set<Class<?>> resolve(ServletContainerInitializer sci) {
        List<String> handled = registry.lookup(sci.getClass()).descriptor().handlesTypes();
        if (handled.isEmpty()) {
            return null; // NOSONAR java:S1168 - HandlesTypesResolver: null means no @HandlesTypes, Servlet 6.1 section 8.2.4 passes null to onStartup
        }
        Set<String> handledSet = Set.copyOf(handled);
        Set<Class<?>> result = new HashSet<>();
        for (IndexEntry entry : entries()) {
            if (handledSet.contains(entry.name()) || Collections.disjoint(entry.related(), handledSet)) {
                continue;
            }
            try {
                result.add(Class.forName(entry.name(), false, loader));
            } catch (ClassNotFoundException | LinkageError e) {
                LOG.log(Level.DEBUG, "Skipping indexed class {0}: not loadable ({1})", entry.name(), e.toString());
            }
        }
        return result.isEmpty() ? null : result;
    }

    private List<IndexEntry> entries() {
        List<IndexEntry> local = entries;
        if (local == null) {
            reading.lock();
            try {
                local = entries;
                if (local == null) {
                    local = readIndex();
                    entries = local;
                }
            } finally {
                reading.unlock();
            }
        }
        return local;
    }

    private List<IndexEntry> readIndex() {
        Map<String, IndexEntry> byName = new LinkedHashMap<>();
        if (useIndex) {
            readIndexes(byName);
        }
        for (var scanned : scanner.get()) {
            Set<String> related = new HashSet<>(scanned.supertypes());
            related.addAll(scanned.annotations());
            byName.putIfAbsent(scanned.name(), new IndexEntry(scanned.name(), related));
        }
        return List.copyOf(byName.values());
    }

    private void readIndexes(Map<String, IndexEntry> byName) {
        Set<String> read = new HashSet<>();
        try {
            var urls = loader.getResources(INDEX_RESOURCE);
            while (urls.hasMoreElements()) {
                readIndexOnce(urls.nextElement(), read, byName);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Cannot enumerate class indexes: {0}", e.toString());
        }
        // A loader shows one resource of a name per module, and --patch-module puts the patch first: the test output
        // Surefire patches into the application's module on the module path hid the application's class index behind
        // the one the test compilation wrote, and an initializer got none of the application's classes
        // (BUG-20261210-123). Each module the loader loads has its index read at its own location as well.
        for (URI location : moduleLocations()) {
            if (!read.contains(rootKeyOf(location))) {
                indexAt(location).ifPresent(url -> readIndexOnce(url, read, byName));
            }
        }
    }

    /** Reads the class index {@code url} unless its root is excluded or already in {@code read}, which it joins. */
    private void readIndexOnce(URL url, Set<String> read, Map<String, IndexEntry> byName) {
        String root = rootKey(url);
        if (!excludedRoots.contains(root) && read.add(root)) {
            readIndex(url, byName);
        }
    }

    /** The locations of the modules of {@link #layers} that {@link #loader} loads, itself or through a parent. */
    private List<URI> moduleLocations() {
        List<URI> locations = new ArrayList<>();
        for (ModuleLayer layer : layers) {
            for (Module module : layer.modules()) {
                if (loads(module.getClassLoader())) {
                    layer.configuration().findModule(module.getName())
                            .flatMap(resolved -> resolved.reference().location())
                            .ifPresent(locations::add);
                }
            }
        }
        return locations;
    }

    /** Whether {@code moduleLoader} is {@link #loader} or one of its parents; never for the bootstrap loader. */
    private boolean loads(ClassLoader moduleLoader) {
        for (ClassLoader l = loader; l != null; l = l.getParent()) {
            if (l.equals(moduleLoader)) {
                return true;
            }
        }
        return false;
    }

    /** The class index in the directory or jar at {@code location}; empty without one, or for another location. */
    private static Optional<URL> indexAt(URI location) {
        if (!"file".equalsIgnoreCase(location.getScheme())) {
            return Optional.empty();
        }
        try {
            Path root = Path.of(location);
            if (Files.isDirectory(root)) {
                Path index = root.resolve(INDEX_RESOURCE);
                return Files.isRegularFile(index) ? Optional.of(index.toUri().toURL()) : Optional.empty();
            }
            if (Files.isRegularFile(root) && jarHoldsIndex(root)) {
                return Optional.of(URI.create("jar:" + root.toUri() + "!/" + INDEX_RESOURCE).toURL());
            }
        } catch (IOException | IllegalArgumentException | FileSystemNotFoundException e) {
            LOG.log(Level.DEBUG, "No class index read at {0}: {1}", location, e.toString());
        }
        return Optional.empty();
    }

    private static boolean jarHoldsIndex(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry(INDEX_RESOURCE) != null;
        }
    }

    /** {@link Fragment#sourceKey} of the jar or directory at {@code location}. */
    private static String rootKeyOf(URI location) {
        try {
            return Fragment.sourceKey(location.toURL());
        } catch (java.net.MalformedURLException | IllegalArgumentException _) {
            return location.toString();
        }
    }

    /** Adds the entries of the class index {@code url} to {@code byName}; an unreadable index is reported and skipped. */
    private static void readIndex(URL url, Map<String, IndexEntry> byName) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(url.openStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                parse(line, url, byName);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Cannot read class index {0}: {1}", url, e.toString());
        }
    }

    /** {@link Fragment#sourceKey} of the jar or directory holding the class index {@code url}. */
    private static String rootKey(URL url) {
        String s = url.toString();
        if (s.endsWith(INDEX_RESOURCE)) s = s.substring(0, s.length() - INDEX_RESOURCE.length());
        try {
            return Fragment.sourceKey(java.net.URI.create(s).toURL());
        } catch (java.net.MalformedURLException | IllegalArgumentException _) {
            return Fragment.sourceKey(url);
        }
    }

    private static void parse(String line, URL url, Map<String, IndexEntry> byName) {
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            return;
        }
        String[] parts = line.split("\\|", -1);
        if (parts.length < 3 || parts[0].isBlank()) {
            LOG.log(Level.DEBUG, "Skipping malformed class index line in {0}: {1}", url, line);
            return;
        }
        String name = parts[0].strip();
        Set<String> related = new HashSet<>();
        for (int i = 1; i <= 2; i++) {
            Arrays.stream(parts[i].split(",")).map(String::strip).filter(s -> !s.isEmpty()).forEach(related::add);
        }
        byName.putIfAbsent(name, new IndexEntry(name, related));
    }
}

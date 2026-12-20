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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Finds the scripts of the {@code classpath:} locations of a datasource.
 *
 * <p>With an application layer, its files are listed by the {@code lister}, which the layer provides, and read by
 * name through the application's loader. Without one, the loader's own {@code getResources} gives the directories,
 * which are walked: a {@code file:} directory, a {@code jar:} entry or a {@code jrt:} path. In both cases
 * sub-folders are read at any depth.
 */
final class ScriptLocations {

    private static final String CLASSPATH = "classpath:";

    /** The most a script may hold: 16 MiB, far above any migration, so that a stray file cannot fill the heap. */
    static final int MAX_SCRIPT_BYTES = 16 * 1024 * 1024;

    private ScriptLocations() {}

    /**
     * The scripts of {@code locations}, in version order.
     *
     * @param locations              {@code classpath:} locations; a bare path means {@code classpath:}
     * @param failOnMissingLocations whether a location with no {@code .sql} file stops the start
     * @param lister                 the files under a directory of the application layer, as resource names, or
     *                               {@code null} without a layer, where the loader's directories are scanned
     * @param loader                 the loader that serves the application's files
     * @return the scripts, each version once
     * @throws IllegalArgumentException for a location that is not {@code classpath:}, a {@code .sql} file whose
     *                                  name is not a script's, a script that is not UTF-8, or one that
     *                                  {@link SqlSplitter} refuses (an unterminated comment, say)
     * @throws IllegalStateException    for an empty location when {@code failOnMissingLocations}, and for two
     *                                  scripts of one version
     * @throws UncheckedIOException     when a directory or a file cannot be read
     * @throws IllegalStateException    also for a script above {@link #MAX_SCRIPT_BYTES}
     */
    static List<Script> find(List<String> locations, boolean failOnMissingLocations,
                             Function<String, List<String>> lister, ClassLoader loader) {
        return find(locations, failOnMissingLocations, lister, loader, MAX_SCRIPT_BYTES);
    }

    /** {@link #find(List, boolean, Function, ClassLoader)} with the size cap of a script given, for the tests. */
    static List<Script> find(List<String> locations, boolean failOnMissingLocations,
                             Function<String, List<String>> lister, ClassLoader loader, int maxBytes) {
        List<Script> scripts = new ArrayList<>();
        for (String location : locations) {
            String directory = directory(location);
            List<Source> sources = new ArrayList<>();
            try {
                if (lister != null) {
                    listed(directory, lister, loader, maxBytes, sources);
                } else {
                    scanned(directory, loader, maxBytes, sources);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("vdsmlt: cannot read the location '" + location + "'", e);
            }
            if (sources.isEmpty() && failOnMissingLocations) {
                throw new IllegalStateException("vdsmlt: the location '" + location + "' holds no .sql file, and"
                        + " vidocq.migration.failOnMissingLocations is true: check the location and that the scripts"
                        + " are in the application");
            }
            for (Source source : sources) {
                Script.parse(source.relativePath(), source.text()).ifPresent(script -> {
                    checkSplits(script);
                    scripts.add(script);
                });
            }
        }
        scripts.sort((a, b) -> Script.VERSION_ORDER.compare(a.version(), b.version()));
        for (int i = 1; i < scripts.size(); i++) {
            Script previous = scripts.get(i - 1);
            Script script = scripts.get(i);
            if (Script.VERSION_ORDER.compare(previous.version(), script.version()) == 0) {
                throw new IllegalStateException("vdsmlt: two scripts have the version " + script.version() + ": '"
                        + previous.path() + "' and '" + script.path() + "'. Give one of them another version");
            }
        }
        return scripts;
    }

    /**
     * Splits the script now, as the run will, so that a script the splitter refuses stops the start naming its
     * file, before any connection is opened.
     */
    private static void checkSplits(Script script) {
        try {
            SqlSplitter.split(script.text());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("vdsmlt: the script '" + script.path() + "' cannot be split into"
                    + " statements: " + e.getMessage(), e);
        }
    }

    /** One {@code .sql} file of a location. */
    private record Source(String relativePath, String text) {}

    /** The resource directory of a location, without its prefix and its slashes. */
    private static String directory(String location) {
        String path = location.strip();
        if (path.regionMatches(true, 0, CLASSPATH, 0, CLASSPATH.length())) {
            path = path.substring(CLASSPATH.length());
        } else if (path.matches("(?s)[A-Za-z][A-Za-z0-9+.-]*:.*")) {
            throw new IllegalArgumentException("vdsmlt reads classpath: locations only, not '" + location + "'");
        }
        int start = 0;
        int end = path.length();
        while (start < end && path.charAt(start) == '/') {
            start++;
        }
        while (end > start && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(start, end);
    }

    private static boolean isSql(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".sql");
    }

    /** The files the application layer lists under {@code directory}, read by name through {@code loader}. */
    private static void listed(String directory, Function<String, List<String>> lister, ClassLoader loader,
                               int maxBytes, List<Source> sources) throws IOException {
        String prefix = directory.isEmpty() ? "" : directory + "/";
        for (String name : lister.apply(directory)) {
            if (name.startsWith(prefix) && isSql(name)) {
                try (InputStream in = loader.getResourceAsStream(name)) {
                    if (in == null) {
                        throw new IOException("the application lists " + name + " but cannot read it");
                    }
                    sources.add(new Source(name.substring(prefix.length()), decode(name, read(name, in, maxBytes))));
                }
            }
        }
    }

    /** The files of every directory {@code loader} finds under {@code directory}. */
    private static void scanned(String directory, ClassLoader loader, int maxBytes, List<Source> sources)
            throws IOException {
        Enumeration<URL> roots = loader.getResources(directory);
        while (roots.hasMoreElements()) {
            URL root = roots.nextElement();
            if ("jar".equals(root.getProtocol())) {
                jar(root, maxBytes, sources);
            } else {
                walk(root, maxBytes, sources);
            }
        }
    }

    /** A {@code file:} directory or a {@code jrt:} path. */
    private static void walk(URL url, int maxBytes, List<Source> sources) throws IOException {
        Path root;
        try {
            root = Path.of(url.toURI());
        } catch (URISyntaxException | FileSystemNotFoundException | IllegalArgumentException e) {
            throw new IOException("vdsmlt cannot read a " + url.getProtocol() + ": directory (" + url + "): add the"
                    + " scripts to a directory or a jar of the class path", e);
        }
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (isSql(relative)) {
                    sources.add(new Source(relative, decode(file.toString(), readFile(file, maxBytes))));
                }
            }
        }
    }

    /** The entries of a jar under the directory of {@code url}. */
    private static void jar(URL url, int maxBytes, List<Source> sources) throws IOException {
        JarURLConnection connection = (JarURLConnection) url.openConnection();
        connection.setUseCaches(false);
        String entryName = connection.getEntryName();
        String prefix = entryName == null || entryName.isEmpty() ? "" : withoutTrailingSlashes(entryName) + "/";
        try (JarFile jar = connection.getJarFile()) {
            for (var entries = jar.entries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.startsWith(prefix) && isSql(name)) {
                    if (entry.getSize() > maxBytes) {
                        throw tooLarge(name, maxBytes);
                    }
                    try (InputStream in = jar.getInputStream(entry)) {
                        String text = decode(name, read(name, in, maxBytes));
                        sources.add(new Source(name.substring(prefix.length()), text));
                    }
                }
            }
        }
    }

    private static String withoutTrailingSlashes(String name) {
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '/') {
            end--;
        }
        return name.substring(0, end);
    }

    private static byte[] readFile(Path file, int maxBytes) throws IOException {
        if (Files.size(file) > maxBytes) {
            throw tooLarge(file.toString(), maxBytes);
        }
        try (InputStream in = Files.newInputStream(file)) {
            return read(file.toString(), in, maxBytes);
        }
    }

    /** The bytes of a script, read through a bounded stream: a size announced beforehand can lie. */
    private static byte[] read(String name, InputStream in, int maxBytes) throws IOException {
        byte[] bytes = in.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw tooLarge(name, maxBytes);
        }
        return bytes;
    }

    private static IllegalStateException tooLarge(String name, int maxBytes) {
        return new IllegalStateException("vdsmlt: the script '" + name + "' is larger than the limit of " + maxBytes
                + " bytes: split it into several scripts");
    }

    /**
     * The text of a script, which must be UTF-8: a replaced character would silently change its checksum. A leading
     * byte order mark is not text: a database would reject it.
     */
    private static String decode(String name, byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("vdsmlt: the script '" + name + "' is not UTF-8: convert it", e);
        }
    }
}

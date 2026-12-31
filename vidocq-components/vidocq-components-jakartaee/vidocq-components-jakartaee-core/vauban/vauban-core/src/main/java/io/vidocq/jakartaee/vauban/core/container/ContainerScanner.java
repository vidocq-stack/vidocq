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
package io.vidocq.jakartaee.vauban.core.container;

import java.io.IOException;
import java.util.List;

/**
 * Bean-class discovery on disk: package/directory/JAR scanning, build-time
 * {@code vauban-beans.list} and BCE ServiceLoader resources, forced discovery of
 * {@code beans.xml} archives, and encrypted SJAR handling through the plugin SPI.
 * Extracted from {@link VaubanContainerBuilder} (which keeps the public fluent
 * API and delegates); every discovered class lands in the host via
 * {@link VaubanContainerBuilder#addBeanClass(Class)}.
 */
final class ContainerScanner {

    private static final System.Logger LOG = System.getLogger(ContainerScanner.class.getName());

    private static final String CLASS_SUFFIX = ".class";
    private static final String FILE_PREFIX = "file:";
    private static final String BEANS_LIST = "META-INF/vauban-beans.list";
    private static final String BEANS_XML = "META-INF/beans.xml";

    private final VaubanContainerBuilder host;

    ContainerScanner(VaubanContainerBuilder host) {
        this.host = host;
    }

    private ClassLoader effectiveClassLoader() {
        return host.classLoader != null ? host.classLoader
                : Thread.currentThread().getContextClassLoader();
    }

    void scanPackage(String packageName) {
        var cl = effectiveClassLoader();
        scanPackage(packageName, true, cl, className -> tryAddBeanClass(className, cl));
    }

    /** The classes of a package, and of its sub-packages if asked, each a bean as in an {@code all} archive. */
    void scanSyntheticArchivePackage(String packageName, boolean recursively) {
        var cl = effectiveClassLoader();
        scanPackage(packageName, recursively, cl, className -> tryAddArchiveClass(className, cl, true));
    }

    private static void scanPackage(String packageName, boolean recursively, ClassLoader cl,
                                    java.util.function.Consumer<String> onClass) {
        var packagePath = packageName.replace('.', '/');
        try {
            var resources = cl.getResources(packagePath);
            while (resources.hasMoreElements()) {
                var url = resources.nextElement();
                if ("file".equals(url.getProtocol())) {
                    scanDirectory(java.nio.file.Path.of(url.toURI()), packageName, recursively, onClass);
                } else {
                    var archive = ArchiveRoot.of(url, packagePath);
                    if (archive.isPresent()) {
                        scanJarEntries(archive.get(), packagePath + "/", recursively, onClass);
                    }
                }
            }
        } catch (Exception e) {
            throw new ContainerOperationException("Failed to scan package: " + packageName, e);
        }
    }

    private static void scanDirectory(java.nio.file.Path dir, String packageName, boolean recursively,
                                      java.util.function.Consumer<String> onClass) throws IOException {
        if (!java.nio.file.Files.isDirectory(dir)) return;
        try (var stream = java.nio.file.Files.walk(dir, recursively ? Integer.MAX_VALUE : 1)) {
            stream.filter(p -> p.toString().endsWith(CLASS_SUFFIX))
                    .forEach(p -> {
                        var relative = dir.relativize(p).toString();
                        var className = packageName + "." + relative
                                .replace(java.io.File.separatorChar, '.')
                                .replace(CLASS_SUFFIX, "");
                        onClass.accept(className);
                    });
        }
    }

    /** {@code packagePrefix} ends with a slash: {@code com/acme/shop/} is no prefix of {@code com/acme/shopping/}. */
    private static void scanJarEntries(ArchiveRoot root, String packagePrefix, boolean recursively,
                                       java.util.function.Consumer<String> onClass) throws IOException {
        var start = root.prefix() + packagePrefix;
        try (var jarFile = new java.util.jar.JarFile(root.file().toFile())) {
            jarFile.entries().asIterator().forEachRemaining(entry -> {
                var name = entry.getName();
                if (name.startsWith(start) && name.endsWith(CLASS_SUFFIX)
                        && (recursively || name.indexOf('/', start.length()) < 0)) {
                    onClass.accept(name.substring(root.prefix().length()).replace('/', '.')
                            .replace(CLASS_SUFFIX, ""));
                }
            });
        }
    }

    private void tryAddBeanClass(String className, ClassLoader cl) {
        try {
            // Skip generated proxies and interceptor subclasses
            if (className.contains("_ClientProxy") || className.contains("$Intercepted")
                    || className.contains("$$")) return;
            var clazz = Class.forName(className, false, cl);
            if (clazz.isAnnotation() || clazz.isInterface() || clazz.isSynthetic()) return;
            host.addDiscoveredClass(clazz);
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            // Skipped, but said: a whole archive's beans once vanished this way without a word,
            // their package split into another module of the layer (Vidocq/grimm#15).
            LOG.log(System.Logger.Level.WARNING,
                    "{0} is listed as a bean but cannot be loaded ({1}); its bean is skipped. On the module "
                            + "path, its package may be split with another module, or a module it needs missing.",
                    className, e.toString());
        }
    }

    /** Adds the classes {@code list} names, and their packages to {@code packages}. */
    private void readBeansList(java.net.URL list, ClassLoader cl, java.util.Set<String> packages)
            throws IOException {
        try (var reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(OwnedResourceReads.open(list), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                var className = line.strip();
                if (!className.isEmpty() && !className.startsWith("#")) {
                    tryAddBeanClass(className, cl);
                    int dot = className.lastIndexOf('.');
                    if (dot > 0) {
                        packages.add(className.substring(0, dot));
                    }
                }
            }
        }
    }

    void scanClasspath() {
        var cl = effectiveClassLoader();

        // 1. Auto-detect encrypted JARs on the classpath and register them
        scanEncryptedJarsOnClasspath(cl);

        // 2. Track which classpath sources have the BCE-processed marker
        try {
            var markerUrls = cl.getResources(
                    io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer.BCE_PROCESSED_MARKER);
            while (markerUrls.hasMoreElements()) {
                host.bceProcessedSources.addArchiveOf(markerUrls.nextElement(),
                        io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer.BCE_PROCESSED_MARKER);
            }
        } catch (java.io.IOException _) {
            // No marker can be read: no source counts as processed by a build compatible extension.
        }

        // 3. Read vauban-beans.list files from all JARs/directories
        var listedPackages = new java.util.TreeSet<String>();
        try {
            var urls = cl.getResources(BEANS_LIST);
            while (urls.hasMoreElements()) {
                readBeansList(urls.nextElement(), cl, listedPackages);
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Failed to scan classpath for vauban-beans.list", e);
        }
        // The generated provider of each listed package, which no provides clause may register (BUG-20261119-72).
        for (var listedPackage : listedPackages) {
            var provider = ComponentProviders.listedIn(listedPackage, cl);
            if (provider != null) {
                host.listedProviders.add(provider);
            }
        }

        // 4. Read META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension
        // (CDI 4.1 standard ServiceLoader contract for BCEs). These classes are not beans themselves
        // but Vauban's BCE pipeline needs them registered as such so the discovery phase can find
        // them via ReflectionValidator.isBuildCompatibleExtension().
        scanBuildCompatibleExtensionsServiceLoader(cl);
    }

    /**
     * Reads {@code META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension}
     * from every classpath source and adds each declared BCE class as a "bean class" so the runtime
     * BCE pipeline ({@link io.vidocq.jakartaee.vauban.core.extensions.BceProcessor}) can pick it up.
     *
     * <p>Without this step Vauban silently ignores BCEs declared via the standard CDI 4.1
     * ServiceLoader contract — they are only discovered when listed in {@code vauban-beans.list},
     * which is non-standard and surprises users porting from Weld/OpenWebBeans.
     */
    private void scanBuildCompatibleExtensionsServiceLoader(ClassLoader cl) {
        try {
            var urls = cl.getResources(
                    "META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension");
            while (urls.hasMoreElements()) {
                var url = urls.nextElement();
                try (var reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(OwnedResourceReads.open(url), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int hash = line.indexOf('#');
                        var className = (hash >= 0 ? line.substring(0, hash) : line).strip();
                        if (!className.isEmpty()) {
                            tryAddBeanClass(className, cl);
                        }
                    }
                }
            }
        } catch (java.io.IOException _) {
            // non-fatal — classpath scan failure
        }
    }

    /**
     * The {@code bean-discovery-mode} of a bean archive (CDI 4.1 §"Bean archives"). An empty
     * {@code beans.xml}, or one without the attribute, is {@link #ANNOTATED} since CDI 4.0.
     */
    enum BeanDiscoveryMode {
        ALL, ANNOTATED, NONE;

        private static final java.util.regex.Pattern COMMENT =
                java.util.regex.Pattern.compile("<!--.*?-->", java.util.regex.Pattern.DOTALL);
        /**
         * The attribute and its quoted value. The value is stripped after the match: spaces matched inside the
         * pattern, around a value that may hold spaces itself, backtrack polynomially (Sonar java:S5852).
         */
        private static final java.util.regex.Pattern ATTRIBUTE =
                java.util.regex.Pattern.compile("bean-discovery-mode\\s*+=\\s*+([\"'])([^\"']*+)\\1");

        static BeanDiscoveryMode of(String beansXml) {
            var matcher = ATTRIBUTE.matcher(COMMENT.matcher(beansXml).replaceAll(""));
            if (!matcher.find()) return ANNOTATED;
            var value = matcher.group(2).strip();
            return switch (value) {
                case "all" -> ALL;
                case "annotated" -> ANNOTATED;
                case "none" -> NONE;
                default -> throw new IllegalArgumentException(
                        "invalid bean-discovery-mode \"" + value + "\" (expected all, annotated or none)");
            };
        }
    }

    void scanBeanArchivesFromClasspath() {
        scanBeanArchives(false, archive -> { });
    }

    /**
     * Scans the bean archives that no Vauban build step processed: those without a Vauban index
     * ({@code META-INF/vauban-beans.list}), a generated component provider or the processed marker. Their
     * beans are not in {@link #scanClasspath()}'s indexes; a processed archive is left to it, since scanning
     * it too would register its beans twice. {@code onArchive} receives the root of every archive scanned.
     */
    void scanUnprocessedBeanArchives(java.util.function.Consumer<java.net.URL> onArchive) {
        scanBeanArchives(true, onArchive);
    }

    /** The entries whose presence means that a Vauban build step indexed the archive. */
    private static final List<String> PROCESSED_MARKERS = List.of(BEANS_LIST,
            "META-INF/vauban-bce-processed", "META-INF/services/io.vidocq.jakartaee.vauban.api.VaubanComponentProvider");

    private void scanBeanArchives(boolean unprocessedOnly, java.util.function.Consumer<java.net.URL> onArchive) {
        var cl = effectiveClassLoader();
        try {
            var beansXmlUrls = cl.getResources(BEANS_XML);
            while (beansXmlUrls.hasMoreElements()) {
                var beansXmlUrl = beansXmlUrls.nextElement();
                var mode = discoveryMode(beansXmlUrl);
                if (mode != BeanDiscoveryMode.NONE) {
                    scanBeanArchive(beansXmlUrl, cl, mode == BeanDiscoveryMode.ALL, unprocessedOnly, onArchive);
                }
            }
        } catch (java.io.IOException _) {
            // non-fatal — classpath scan failure
        }
    }

    /** The discovery mode a {@code beans.xml} declares; one that cannot be read fails the deployment. */
    private static BeanDiscoveryMode discoveryMode(java.net.URL beansXmlUrl) {
        try (var in = OwnedResourceReads.open(beansXmlUrl)) {
            return BeanDiscoveryMode.of(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException e) {
            throw new jakarta.enterprise.inject.spi.DeploymentException(
                    "Cannot read the bean discovery mode of " + beansXmlUrl + ": " + e.getMessage(), e);
        }
    }

    /**
     * Scans the archive a {@code beans.xml} belongs to, a jar or a directory of classes, unless
     * {@code unprocessedOnly} and a Vauban build step indexed it. An archive that cannot be read is skipped.
     */
    private void scanBeanArchive(java.net.URL beansXmlUrl, ClassLoader cl, boolean forced, boolean unprocessedOnly,
                                 java.util.function.Consumer<java.net.URL> onArchive) {
        try {
            var archive = ArchiveRoot.of(beansXmlUrl, BEANS_XML);
            if (archive.isPresent()) {
                scanJarBeanArchive(archive.get(), cl, forced, unprocessedOnly, onArchive);
            } else if (beansXmlUrl.toString().startsWith(FILE_PREFIX)) {
                scanDirectoryBeanArchive(beansXmlUrl, cl, forced, unprocessedOnly, onArchive);
            }
        } catch (Exception _) {
            // skip problematic archives
        }
    }

    /** The classes of an archive file, unless {@code unprocessedOnly} and a Vauban build step indexed it. */
    private void scanJarBeanArchive(ArchiveRoot root, ClassLoader cl, boolean forced, boolean unprocessedOnly,
                                    java.util.function.Consumer<java.net.URL> onArchive) throws IOException {
        try (var jarFile = new java.util.jar.JarFile(root.file().toFile())) {
            if (unprocessedOnly && PROCESSED_MARKERS.stream()
                    .anyMatch(marker -> jarFile.getEntry(root.prefix() + marker) != null)) return;
            scanJarEntries(jarFile, root, cl, forced);
        }
        onArchive.accept(root.url());
    }

    /**
     * Where the classes of an archive file start: at its root in a jar, under {@code WEB-INF/classes/} in a WAR the
     * server does not expand (BUG-20261204-82).
     *
     * @param file   the jar or the WAR
     * @param prefix empty, or the path of the classes in the archive, which ends with a slash
     */
    private record ArchiveRoot(java.nio.file.Path file, String prefix) {

        /** The schemes that name an entry of a local archive file. Open Liberty's is {@code wsjar:}. */
        private static final List<String> SCHEMES = List.of("jar:", "wsjar:");
        private static final String SEPARATOR = "!/";

        /**
         * The root from which {@code resource}, whose URL this is, is named {@code name}. Empty when the URL names no
         * local archive file, or an archive nested in another.
         */
        static java.util.Optional<ArchiveRoot> of(java.net.URL resource, String name) {
            var url = resource.toString();
            for (var scheme : SCHEMES) {
                int separator = url.indexOf(SEPARATOR);
                if (url.startsWith(scheme + FILE_PREFIX) && separator > 0 && separator == url.lastIndexOf(SEPARATOR)
                        && ProcessedArchives.location(url.substring(scheme.length(), separator))
                                instanceof ProcessedArchives.Location.Local(java.nio.file.Path file)) {
                    return java.util.Optional.of(
                            new ArchiveRoot(file, prefixOf(url.substring(separator + SEPARATOR.length()), name)));
                }
            }
            return java.util.Optional.empty();
        }

        private static String prefixOf(String entry, String name) {
            var path = entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry;
            return path.endsWith("/" + name) ? path.substring(0, path.length() - name.length()) : "";
        }

        java.net.URL url() throws IOException {
            return java.net.URI.create("jar:" + file.toUri().toURL() + SEPARATOR + prefix).toURL();
        }
    }

    /** {@code file:/path/classes/META-INF/beans.xml}: the archive is the directory above {@code META-INF}. */
    private void scanDirectoryBeanArchive(java.net.URL beansXmlUrl, ClassLoader cl, boolean forced,
                                          boolean unprocessedOnly, java.util.function.Consumer<java.net.URL> onArchive)
            throws java.net.URISyntaxException, IOException {
        var beansXmlPath = java.nio.file.Path.of(beansXmlUrl.toURI());
        var classesRoot = beansXmlPath.getParent().getParent();
        if (unprocessedOnly && PROCESSED_MARKERS.stream()
                .anyMatch(marker -> java.nio.file.Files.exists(classesRoot.resolve(marker)))) return;
        scanDirectory(classesRoot, cl, forced);
        onArchive.accept(classesRoot.toUri().toURL());
    }

    private void scanJarEntries(java.util.jar.JarFile jarFile, ArchiveRoot root, ClassLoader cl, boolean forced) {
        jarFile.entries().asIterator().forEachRemaining(entry -> {
            var name = entry.getName();
            if (!name.startsWith(root.prefix()) || !name.endsWith(CLASS_SUFFIX)) return;
            if (name.contains("module-info") || name.contains("package-info")) return;
            var className = name.substring(root.prefix().length()).replace('/', '.').replace(CLASS_SUFFIX, "");
            tryAddArchiveClass(className, cl, forced);
        });
    }

    private void scanDirectory(java.nio.file.Path rootDir, ClassLoader cl, boolean forced) {
        if (!java.nio.file.Files.isDirectory(rootDir)) return;
        try (var stream = java.nio.file.Files.walk(rootDir)) {
            stream.filter(p -> p.toString().endsWith(CLASS_SUFFIX))
                    .forEach(p -> {
                        var relative = rootDir.relativize(p).toString();
                        var className = relative
                                .replace(java.io.File.separatorChar, '.')
                                .replace('/', '.')
                                .replace(CLASS_SUFFIX, "");
                        tryAddArchiveClass(className, cl, forced);
                    });
        } catch (Exception _) {
            // An unreadable directory contributes no class.
        }
    }

    /**
     * Adds a class of a bean archive. In an {@code all} archive ({@code forced}) every concrete class
     * is a bean; in an {@code annotated} one, discovery keeps only those with a bean-defining annotation.
     */
    private void tryAddArchiveClass(String className, ClassLoader cl, boolean forced) {
        try {
            if (className.contains("_ClientProxy") || className.contains("$Intercepted")
                    || className.contains("$$")) return;
            var clazz = Class.forName(className, false, cl);
            if (clazz.isAnnotation() || clazz.isInterface() || clazz.isSynthetic()) return;
            if (clazz.isAnonymousClass() || clazz.isLocalClass()) return;
            if (java.lang.reflect.Modifier.isAbstract(clazz.getModifiers())) return;
            host.addDiscoveredClass(clazz);
            if (forced) host.forcedDiscoveryClasses.add(clazz);
        } catch (ClassNotFoundException | NoClassDefFoundError _) {
            // Skip unloadable classes
        }
    }

    /**
     * Scan the classpath for JARs containing {@code META-INF/vauban.header}
     * and automatically load their encrypted classes via the plugin system.
     */
    private void scanEncryptedJarsOnClasspath(ClassLoader cl) {
        try {
            // SJAR v2 marker entry. Must match io.vidocq.jakartaee.vauban.sjar.SjarHeader.HEADER_ENTRY.
            // Referenced as a literal to avoid a vauban-core -> vauban-sjar module dependency.
            var header = "META-INF/vauban.header";
            var markers = cl.getResources(header);
            while (markers.hasMoreElements()) {
                // The jar's path decoded from its URL: a space is %20 there (BUG-20261115-08).
                ProcessedArchives.localJarOf(markers.nextElement(), header).ifPresent(this::loadEncryptedJar);
            }
        } catch (java.io.IOException _) {
            // Classpath scan failure — non-fatal
        }
    }

    /** Decrypts and scans one encrypted JAR; a failure is logged and leaves its beans out. */
    private void loadEncryptedJar(java.nio.file.Path jarPath) {
        try {
            loadPluginsIfNeeded();
            scanSjar(jarPath);
        } catch (SecurityException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "Cannot decrypt encrypted JAR {0}: {1}", jarPath.getFileName(), e.getMessage());
            LOG.log(System.Logger.Level.WARNING,
                    "Set VAUBAN_SJAR_KEY environment variable or call builder.pluginContext() with the decryption key.");
            LOG.log(System.Logger.Level.WARNING,
                    "Beans from this JAR will NOT be available.");
        } catch (IllegalStateException _) {
            LOG.log(System.Logger.Level.WARNING,
                    "Encrypted JAR {0} found but no ByteSourcePlugin available.", jarPath.getFileName());
            LOG.log(System.Logger.Level.WARNING,
                    "Add vauban-sjar to the classpath/module path.");
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING,
                    "Failed to load encrypted JAR " + jarPath.getFileName(), e);
        }
    }

    void scanSjar(java.nio.file.Path sjarPath) {
        loadPluginsIfNeeded();
        var ctx = getPluginContext();
        var cl = effectiveClassLoader();

        var handled = host.byteSourcePlugins.stream().anyMatch(p -> p.handles(sjarPath));
        if (!handled) {
            throw new IllegalStateException("No plugin can handle: " + sjarPath
                    + ". Register a ByteSourcePlugin or add vauban-sjar to the module path.");
        }
        // Universal loader engine: byte-source resolution (sjar decryption) chained with
        // the class transformers (cdi-proxifier weaving) before definition — the
        // decrypt → weave composition is only possible here.
        try {
            var engineLoader = io.vidocq.jakartaee.vauban.classloader.VaubanClassLoader.of(
                    java.util.List.of(sjarPath), cl, ctx, host.byteSourcePlugins);
            addSjarBeans(sjarPath, engineLoader);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Failed to scan SJAR: " + sjarPath, e);
        }
    }

    /**
     * Adds the beans of an encrypted jar as the start finds them on the module path, where the jar is a module like any
     * other: the classes its build-time index lists, or the classes of a bean archive, and none when it is neither.
     * Taking every class would put in the build's record of the frozen extensions beans that the start does not see,
     * and that record would never match the deployment (VIDOCQ-GEN-003 at each start).
     */
    private void addSjarBeans(java.nio.file.Path sjarPath, io.vidocq.jakartaee.vauban.classloader.VaubanClassLoader engineLoader)
            throws IOException {
        // META-INF stays clear in an encrypted jar: its index and beans.xml are read as in any jar.
        try (var jar = new java.util.jar.JarFile(sjarPath.toFile())) {
            var index = jar.getEntry(BEANS_LIST);
            if (index != null) {
                var listed = new String(jar.getInputStream(index).readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8).lines()
                        .map(String::strip)
                        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .collect(java.util.stream.Collectors.toSet());
                engineLoader.managedClassNames().stream().filter(listed::contains)
                        .forEach(className -> tryAddBeanClass(className, engineLoader));
                return;
            }
            var beansXml = jar.getEntry(BEANS_XML);
            if (beansXml == null) {
                return;
            }
            var mode = BeanDiscoveryMode.of(new String(jar.getInputStream(beansXml).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            if (mode != BeanDiscoveryMode.NONE) {
                for (var className : engineLoader.managedClassNames()) {
                    tryAddArchiveClass(className, engineLoader, mode == BeanDiscoveryMode.ALL);
                }
            }
        }
    }

    private void loadPluginsIfNeeded() {
        if (host.byteSourcePlugins.isEmpty()) {
            java.util.ServiceLoader.load(io.vidocq.jakartaee.vauban.classloader.spi.ByteSourcePlugin.class)
                    .forEach(host.byteSourcePlugins::add);
            host.byteSourcePlugins.sort(java.util.Comparator.comparingInt(
                    io.vidocq.jakartaee.vauban.classloader.spi.ByteSourcePlugin::priority));
        }
    }

    private io.vidocq.jakartaee.vauban.classloader.spi.PluginContext getPluginContext() {
        if (host.pluginContext != null) return host.pluginContext;
        // Try to create a default key provider (resolves from env/system properties)
        try {
            var providerClass = Class.forName("io.vidocq.jakartaee.vauban.sjar.SjarKeyProvider");
            return (io.vidocq.jakartaee.vauban.classloader.spi.PluginContext) providerClass.getDeclaredConstructor().newInstance();
        } catch (Exception _) {
            // No vauban-sjar key provider: the plugins get an empty context.
            return io.vidocq.jakartaee.vauban.classloader.spi.PluginContext.empty();
        }
    }

}

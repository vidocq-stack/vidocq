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
package io.vidocq.runtime.spi;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.ModuleReader;
import java.lang.module.ResolvedModule;
import java.net.URL;
import java.util.List;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The module layer Vidocq boots the application in, when it boots it in one of its own: under
 * {@code vidocq:dev} and {@code vidocq:run}, from the launcher {@code vidocq:package} writes by default,
 * and after {@code Vidocq.run} re-layers a trampoline's application.
 *
 * <p>In such a launch the application's archives are off the JVM's class and module paths. The thread
 * context class loader serves each of their files by name, but no class loader lists a directory of
 * them: {@code getResources("db/migration")} finds nothing. A library that scans a directory of the
 * application, such as a schema-migration engine, {@linkplain #list lists it from this layer} and reads
 * each file by name through the context class loader.
 *
 * <p>Vidocq implements this interface; an extension calls {@link #current()}.
 */
public interface ApplicationLayer {

    /**
     * The application layer this JVM installed, as it stands now: a dev reload replaces it.
     *
     * @return the layer, or empty when the application was not booted in a layer of its own
     */
    Optional<ModuleLayer> layer();

    /**
     * The application module, as the startup banner names it: the module of the class that called
     * {@code Vidocq.run}, else the one {@code -Dvidocq.app.main} or {@code -Dvidocq.app.module} names, else the
     * {@code -m} module, else, under {@code @VidocqTest}, the module of its test layer. Never guessed among the
     * application's archives.
     *
     * @return the module; empty by default, for an implementation that does not know it
     */
    default Optional<Module> module() {
        return Optional.empty();
    }

    /**
     * The roots of the application's own classes, for a container that scans them, when no build-time index lists
     * those classes: an archive deployed as it is, such as a war an Arquillian runner hands over, whose
     * {@code WEB-INF/classes} hold neither a {@code web.xml} nor an annotated component, and still has its classes
     * handed to a {@code @HandlesTypes} initializer (Servlet 6.1 §8.2.4).
     *
     * @return the directories or jars, as URLs; empty by default, for an implementation that does not know them
     */
    default List<URL> roots() {
        return List.of();
    }

    /**
     * The application layer of the running Vidocq.
     *
     * @return the layer; empty when there is none, in a flat or class-path launch, and when no
     *         runtime implements this interface, as in the unit tests of an extension
     */
    static Optional<ModuleLayer> current() {
        return first(ApplicationLayer::layer);
    }

    /**
     * The application module of the running Vidocq, for an extension that declares something for the
     * application by default, such as the persistence unit of its entities.
     *
     * @return the module; empty when the application is not a named module, and when no runtime
     *         implements this interface
     */
    static Optional<Module> applicationModule() {
        return first(ApplicationLayer::module);
    }

    /**
     * The roots of the application's own classes, as the first implementation that knows them gives them.
     *
     * @return the roots; empty when no implementation knows them, as in a build-time indexed application, and when
     *         no runtime implements this interface
     */
    static List<URL> applicationRoots() {
        return first(provider -> Optional.of(provider.roots()).filter(roots -> !roots.isEmpty())).orElse(List.of());
    }

    /**
     * The layer whose modules hold the application, for a library that lists a directory of them: the application
     * layer when there is one; else the layer of the application module, when the application is a named module.
     * That second case is a launch with one layer, such as a jlink image (Vidocq/vidocq#580): there too no class
     * loader lists a directory, since an image has no directory entry, and {@link #list} reads the modules instead.
     *
     * @return the layer; empty in a class-path launch, and when no runtime implements this interface
     */
    static Optional<ModuleLayer> home() {
        Optional<ModuleLayer> layer = current();
        return layer.isPresent() ? layer : applicationModule().filter(Module::isNamed).map(Module::getLayer);
    }

    /** What the first implementation that knows it answers. */
    private static <T> Optional<T> first(Function<ApplicationLayer, Optional<T>> answer) {
        try {
            for (ApplicationLayer provider : ServiceLoader.load(ApplicationLayer.class,
                    ApplicationLayer.class.getClassLoader())) {
                Optional<T> value = answer.apply(provider);
                if (value.isPresent()) {
                    return value;
                }
            }
        } catch (ServiceConfigurationError _) {
            // a provider that cannot be loaded gives nothing
        }
        return Optional.empty();
    }

    /**
     * The files under {@code directory} in the modules of {@code layer}, at any depth: their resource
     * names, such as {@code db/migration/V1__init.sql} for {@code db/migration}. Directories are left out.
     * Only the modules of {@code layer} itself are listed, not those of its parents, and never a module of the JDK
     * ({@code java.*}, {@code jdk.*}), which a launch with one layer holds next to the application's.
     *
     * @param layer     the layer, usually the one {@link #home()} returns
     * @param directory a resource directory, such as {@code db/migration}; a leading or trailing
     *                  {@code /} is ignored, and {@code ""} lists every file
     * @return the names, sorted, each once; an immutable list, empty when there is none
     * @throws UncheckedIOException when a module of the layer cannot be read
     */
    static List<String> list(ModuleLayer layer, String directory) {
        String root = stripSlashes(directory);
        String prefix = root.isEmpty() ? "" : root + "/";
        TreeSet<String> names = new TreeSet<>();
        for (ResolvedModule module : layer.configuration().modules()) {
            if (module.name().startsWith("java.") || module.name().startsWith("jdk.")) {
                continue;
            }
            try (ModuleReader reader = module.reference().open();
                 Stream<String> entries = reader.list()) {
                entries.filter(name -> name.startsWith(prefix) && !name.endsWith("/")).forEach(names::add);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot list the module " + module.name(), e);
            }
        }
        return List.copyOf(names);
    }

    /** {@code path} without its leading and trailing {@code /}. */
    private static String stripSlashes(String path) {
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
}

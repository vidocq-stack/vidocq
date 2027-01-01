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
package io.vidocq.runtime.tooling;

import java.io.IOException;
import java.io.InputStream;
import java.lang.module.FindException;
import java.lang.module.InvalidModuleDescriptorException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;
import java.util.zip.ZipFile;

/**
 * Which jars are Vidocq extensions: those that ship {@value #DESCRIPTOR}, or whose module provides {@value #SPI}. The
 * CLI asks it of the jars Maven resolves for it, the Maven plugin of the project's artifacts (Vidocq/vidocq#314).
 */
public final class ExtensionJars {

    /** The service every Vidocq extension provides. */
    public static final String SPI = "io.vidocq.runtime.spi.VidocqExtension";

    /** Where an extension describes itself to the tools (Vidocq/vidocq#314). */
    static final String DESCRIPTOR = "META-INF/vidocq/extension.properties";

    private ExtensionJars() {}

    /**
     * Whether the extension in {@code jar}, a jar or a reactor module's classes, implements MicroProfile Config: its
     * descriptor names {@value KnownExtensions#CONFIG_SPECIFICATION} in {@code implements} (#925). False for a file
     * without a descriptor, or that cannot be read.
     */
    public static boolean implementsConfig(Path jar) {
        return descriptor(jar).map(d -> KnownExtensions.implementsConfig(d.getProperty("implements", "")))
                .orElse(false);
    }

    /**
     * Whether {@code jar}, a jar or a reactor module's classes, is a Vidocq extension: it ships {@value #DESCRIPTOR},
     * as every extension of the catalog does, or its module provides {@value #SPI}. Ravel, Cervantes and a few others
     * provide no {@value #SPI}: the provides clause alone left them out of {@code vidocq extension list}
     * (BUG-20270101-55).
     */
    public static boolean isExtension(Path jar) {
        return descriptor(jar).isPresent() || providesExtension(jar);
    }

    /** The {@value #DESCRIPTOR} of {@code jar}: empty without one, or when it cannot be read. */
    private static Optional<Properties> descriptor(Path jar) {
        Properties descriptor = new Properties();
        try {
            if (Files.isDirectory(jar)) {
                Path file = jar.resolve(DESCRIPTOR);
                if (!Files.isRegularFile(file)) {
                    return Optional.empty();
                }
                try (InputStream in = Files.newInputStream(file)) {
                    descriptor.load(in);
                }
            } else if (Files.isRegularFile(jar)) {
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    var entry = zip.getEntry(DESCRIPTOR);
                    if (entry == null) {
                        return Optional.empty();
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        descriptor.load(in);
                    }
                }
            } else {
                return Optional.empty();
            }
        } catch (IOException | IllegalArgumentException _) {
            return Optional.empty();
        }
        return Optional.of(descriptor);
    }

    /**
     * Whether the jar's module — explicit {@code module-info} or, for an automatic module,
     * {@code META-INF/services} — provides the extension SPI. A reactor module resolves to its classes directory,
     * which is read the same way.
     */
    public static boolean providesExtension(Path jar) {
        if (Files.isDirectory(jar)) {
            return directoryProvidesExtension(jar);
        }
        if (!Files.isRegularFile(jar)) {
            return false;
        }
        try {
            return ModuleFinder.of(jar).findAll().stream()
                    .flatMap(ref -> ref.descriptor().provides().stream())
                    .map(ModuleDescriptor.Provides::service)
                    .anyMatch(SPI::equals);
        } catch (FindException | SecurityException _) {
            return false;
        }
    }

    private static boolean directoryProvidesExtension(Path classes) {
        Path moduleInfo = classes.resolve("module-info.class");
        if (!Files.isRegularFile(moduleInfo)) {
            return Files.isRegularFile(classes.resolve("META-INF/services/" + SPI));
        }
        try (InputStream in = Files.newInputStream(moduleInfo)) {
            return ModuleDescriptor.read(in).provides().stream().map(ModuleDescriptor.Provides::service)
                    .anyMatch(SPI::equals);
        } catch (IOException | InvalidModuleDescriptorException _) {
            return false;
        }
    }
}

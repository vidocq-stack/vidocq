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
package io.vidocq.runtime.core.config;

import io.vidocq.runtime.core.config.sources.ApplicationPropertiesConfigSource;
import io.vidocq.runtime.core.config.sources.ExternalFileConfigSource;
import io.vidocq.runtime.core.config.sources.VidocqPropertiesConfigSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The configuration files of an application, read as its configuration sources read them, for a tool that starts the
 * application in another JVM and must see what it will read: {@code vidocq:dev} and the dev services
 * (BUG-20261205-93). The running application reads them through MicroProfile Config.
 */
public final class ApplicationConfigFiles {

    private ApplicationConfigFiles() {
    }

    /**
     * The entries of the external {@code vidocq.properties} an application started in {@code workingDir} reads, with
     * the system properties {@code system} gives and the environment of this JVM: {@code vidocq.config.file}, else
     * {@code vidocq.config.dir}, else {@code VIDOCQ_CONFIG_DIR}, else {@code ${java.home}/conf}, else {@code conf/};
     * a relative path is resolved from {@code workingDir}.
     *
     * @return the entries, empty when there is no external file
     */
    public static Map<String, String> external(UnaryOperator<String> system, Path workingDir) {
        return new ExternalFileConfigSource(ExternalFileConfigSource.locate(system, System::getenv, workingDir))
                .getProperties();
    }

    /**
     * The entries of {@code application.properties} and {@code vidocq.properties} the context class loader finds; a
     * key of both has its {@code vidocq.properties} value (Vidocq/vidocq#829).
     */
    public static Map<String, String> ofClassPath() {
        Map<String, String> entries = new HashMap<>(new ApplicationPropertiesConfigSource().getProperties());
        entries.putAll(new VidocqPropertiesConfigSource().getProperties());
        return Map.copyOf(entries);
    }

    /**
     * Refuses the start when {@code vidocq.config.file} names no file that can be read (BUG-20261205-20).
     *
     * @throws IllegalStateException when the file is missing or cannot be read
     */
    public static void requireNamedFile() {
        ExternalFileConfigSource.requireNamedFile();
    }
}

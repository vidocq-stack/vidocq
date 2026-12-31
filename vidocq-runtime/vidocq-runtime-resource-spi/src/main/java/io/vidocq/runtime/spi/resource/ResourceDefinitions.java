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
package io.vidocq.runtime.spi.resource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.ServiceLoader;

/**
 * The entry point a runtime extension uses to ask the resource definitions of an application, by type. The
 * definitions come from the {@link ResourceDefinitionFile files} the build wrote into the application and from the
 * {@link ResourceDeclarations providers} the runtime loads; a provider definition replaces a file one of the same
 * name. Every call reads the application again: nothing is cached.
 */
public final class ResourceDefinitions {

    private static final System.Logger LOGGER = System.getLogger(ResourceDefinitions.class.getName());

    private ResourceDefinitions() {
    }

    /**
     * The definitions of the given type that the application declares, from its files and from the providers
     * loaded by the {@link ServiceLoader} of this module.
     *
     * @param type        the resource type to keep ({@code datasource}, {@code pool}, ...)
     * @param application the application class loader, or {@code null} to ask the providers only
     * @return the definitions of the type, sorted by name
     */
    public static List<ResourceDefinition> of(String type, ClassLoader application) {
        List<ResourceDeclarations> providers = new ArrayList<>();
        ServiceLoader.load(ResourceDeclarations.class, ResourceDeclarations.class.getClassLoader())
                .forEach(providers::add);
        return of(type, application, providers);
    }

    /**
     * The definitions of the given type that the application declares, from its files and from the given providers,
     * for a caller that has its providers already.
     *
     * @param type        the resource type to keep ({@code datasource}, {@code pool}, ...)
     * @param application the application class loader, or {@code null} to ask the providers only
     * @param providers   the providers to ask, already loaded by the caller
     * @return the definitions of the type, sorted by name
     */
    public static List<ResourceDefinition> of(String type, ClassLoader application, List<ResourceDeclarations> providers) {
        List<ResourceDefinition> fromFiles = new ArrayList<>();
        if (application != null) {
            try {
                Enumeration<URL> resources = application.getResources(ResourceDefinitionFile.path(type));
                while (resources.hasMoreElements()) {
                    readFile(resources.nextElement(), fromFiles);
                }
            } catch (IOException e) {
                LOGGER.log(System.Logger.Level.WARNING, "Cannot list " + ResourceDefinitionFile.path(type), e);
            }
        }
        List<ResourceDefinition> fromProviders = new ArrayList<>();
        for (ResourceDeclarations provider : providers) {
            fromProviders.addAll(provider.declared(application));
        }
        return DefinitionMerge.merge(fromFiles, fromProviders).stream()
                .filter(definition -> definition.type().equals(type))
                .toList();
    }

    /** Opens one file and reads its definitions into {@code fromFiles}; an unreadable file is logged and skipped. */
    private static void readFile(URL url, List<ResourceDefinition> fromFiles) {
        try {
            URLConnection connection = url.openConnection();
            connection.setUseCaches(false);
            try (InputStream in = connection.getInputStream()) {
                fromFiles.addAll(ResourceDefinitionFile.read(in));
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    url + " is not a list of resource definitions the build wrote: build the application again",
                    e);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "Cannot read " + url, e);
        }
    }
}

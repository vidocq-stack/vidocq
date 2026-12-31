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
package io.vidocq.microprofile.grimm.internal.reader;

import io.vidocq.microprofile.grimm.internal.serialization.JsonDeserializer;
import io.vidocq.microprofile.grimm.internal.serialization.YamlDeserializer;
import org.eclipse.microprofile.openapi.models.OpenAPI;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Reads static OpenAPI documents from the deployment classpath.
 * <p>
 * Spec §4.2: OpenAPI documents can be located at:
 * {@code META-INF/openapi.yaml}, {@code META-INF/openapi.yml}, or {@code META-INF/openapi.json}
 * (in that priority order).
 */
public final class StaticFileReader {

    private static final String[] SEARCH_PATHS = {
            "META-INF/openapi.yaml",
            "META-INF/openapi.yml",
            "META-INF/openapi.json"
    };

    /**
     * Optional explicit static document content (path -> raw text) installed by the deployment
     * harness (e.g. the Arquillian container) when the classpath cannot be used to isolate per
     * deployment files. When set, classpath lookup is skipped entirely.
     */
    private static final AtomicReference<StaticDocumentOverride> OVERRIDE = new AtomicReference<>();

    /**
     * Installs an explicit static document, bypassing classpath search.
     *
     * @param resourcePath logical file name (e.g. {@code META-INF/openapi.yaml}); used to choose
     *                     the deserializer (json vs yaml).
     * @param content      raw text content. {@code null} clears any previous override.
     */
    public static void setExplicitDocument(String resourcePath, String content) {
        if (content == null || resourcePath == null) {
            OVERRIDE.set(null);
            return;
        }
        OVERRIDE.set(new StaticDocumentOverride(resourcePath, content));
    }

    /** Clears any explicit document set via {@link #setExplicitDocument(String, String)}. */
    public static void clearExplicitDocument() {
        OVERRIDE.set(null);
    }

    private record StaticDocumentOverride(String resourcePath, String content) {}

    /**
     * Reads the static OpenAPI document from the deployment classpath.
     * <p>
     * Searches for files in priority order: {@code openapi.yaml} > {@code openapi.yml} > {@code openapi.json}.
     *
     * @return An {@code Optional} containing the deserialized {@link OpenAPI} document,
     *         or {@code Optional.empty()} if no file is found
     * @throws IllegalArgumentException if a file is found but cannot be parsed
     */
    public Optional<OpenAPI> readOpenAPI() {
        StaticDocumentOverride override = OVERRIDE.get();
        if (override != null) {
            return Optional.of(deserialize(override.content(), override.resourcePath()));
        }
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        if (classLoader == null) {
            classLoader = StaticFileReader.class.getClassLoader();
        }
        ClassLoader loader = classLoader;
        return firstDocument(resourcePath -> readResource(loader, resourcePath));
    }

    /**
     * Reads static OpenAPI files while trying deployment-related classloaders first.
     */
    public Optional<OpenAPI> readOpenAPI(Iterable<Class<?>> knownDeploymentTypes) {
        StaticDocumentOverride override = OVERRIDE.get();
        if (override != null) {
            return Optional.of(deserialize(override.content(), override.resourcePath()));
        }
        for (ClassLoader classLoader : collectCandidateClassLoaders(knownDeploymentTypes)) {
            Optional<OpenAPI> document = firstDocument(resourcePath -> readResource(classLoader, resourcePath));
            if (document.isPresent()) {
                return document;
            }
        }
        if (knownDeploymentTypes != null) {
            for (Class<?> type : knownDeploymentTypes) {
                Optional<OpenAPI> document = type == null
                        ? Optional.empty()
                        : firstDocument(resourcePath -> readResource(type, resourcePath));
                if (document.isPresent()) {
                    return document;
                }
            }
        }
        return Optional.empty();
    }

    /** The first of the {@link #SEARCH_PATHS} that {@code reader} finds, deserialized. */
    private Optional<OpenAPI> firstDocument(Function<String, Optional<String>> reader) {
        for (String resourcePath : SEARCH_PATHS) {
            Optional<String> content = reader.apply(resourcePath);
            if (content.isPresent()) {
                return Optional.of(deserialize(content.get(), resourcePath));
            }
        }
        return Optional.empty();
    }

    private Set<ClassLoader> collectCandidateClassLoaders(Iterable<Class<?>> knownDeploymentTypes) {
        LinkedHashSet<ClassLoader> classLoaders = new LinkedHashSet<>();

        // The deployment class path (TCCL) always comes first: application
        // classes may resolve parent-first from another loader (embedded
        // Arquillian deployments) while META-INF/openapi.yaml only exists on
        // the deployment loader.
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            classLoaders.add(tccl);
        }

        if (knownDeploymentTypes != null) {
            for (Class<?> type : knownDeploymentTypes) {
                if (type != null && type.getClassLoader() != null) {
                    classLoaders.add(type.getClassLoader());
                }
            }
        }

        return classLoaders;
    }

    private Optional<String> readResource(ClassLoader classLoader, String resourcePath) {
        try (InputStream is = classLoader.getResourceAsStream(resourcePath)) {
            if (is == null) {
                return Optional.empty();
            }
            return Optional.of(readInputStream(is));
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to read resource: " + resourcePath, e);
        }
    }

    private Optional<String> readResource(Class<?> type, String resourcePath) {
        String absolutePath = '/' + resourcePath;
        try (InputStream is = type.getResourceAsStream(absolutePath)) {
            if (is == null) {
                return Optional.empty();
            }
            return Optional.of(readInputStream(is));
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to read resource: " + resourcePath, e);
        }
    }

    private String readInputStream(InputStream is) throws IOException {
        StringBuilder content = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                content.append(line).append('\n');
            }
        }
        return content.toString();
    }

    private OpenAPI deserialize(String content, String resourcePath) {
        if (resourcePath.endsWith(".json")) {
            return new JsonDeserializer().deserialize(content);
        } else if (resourcePath.endsWith(".yaml") || resourcePath.endsWith(".yml")) {
            return new YamlDeserializer().deserialize(content);
        }
        throw new IllegalArgumentException("Unsupported file format: " + resourcePath);
    }
}



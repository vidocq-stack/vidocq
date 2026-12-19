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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every MicroProfile extension requires an implementation of MicroProfile Config, not Ravel by name (Vidocq/vidocq#925):
 * without one its keys would be ignored, and the runtime does not start without one anyway. So each one names the
 * capability, {@code microprofile-config}, in {@code requires-extensions}, for {@code vidocq extension add} to add the
 * default implementation when the project has none, depends on the MicroProfile Config API and {@code requires} it
 * transitively, and neither it nor its codegen bundle depends on an implementation: an application that declares
 * another one gets no Ravel, and no processor of Ravel's that would generate code bound to it.
 */
class MicroProfileExtensionsRequireConfigTest {

    private static final Path EXTENSIONS = Path.of("..", "vidocq-runtime-extensions");
    private static final String CAPABILITY = KnownExtensions.CONFIG_SPECIFICATION;
    private static final String CONFIG_API = "ravel-mp-config-api";
    private static final Pattern REQUIRES_CONFIG_API =
            Pattern.compile("\\brequires\\s+transitive\\s+org\\.eclipse\\.microprofile\\.config\\s*;");
    private static final Pattern REQUIRES_RAVEL =
            Pattern.compile("\\brequires\\s+(transitive\\s+)?io\\.vidocq\\.runtime\\.extensions\\.microprofile\\.ravel\\s*;");
    /** Serves the Swagger UI's static files: it reads no key, and goes with Grimm, which requires the capability. */
    private static final Set<String> READ_NO_CONFIGURATION = Set.of("openapi-ui-grimm");
    private static final String DEPENDENCY_ARTIFACT_ID = "project/dependencies/dependency/artifactId";

    @Test
    void everyMicroProfileExtensionRequiresAnImplementationOfMicroProfileConfig() throws IOException {
        Properties catalog = new Properties();
        catalog.load(new StringReader(ExtensionCatalogTest.render(EXTENSIONS)));
        Set<String> implementations = implementationArtifacts(catalog);
        List<String> checked = new ArrayList<>();
        for (String id : microProfileExtensions(catalog)) {
            Path module = module(catalog.getProperty(id + ".artifactId"));
            List<String> dependencies = dependencies(module.resolve("pom.xml"));
            assertEquals(List.of(), dependencies.stream().filter(implementations::contains).toList(),
                    id + ": its pom must depend on no implementation of " + CAPABILITY);
            assertTrue(dependencies.contains(CONFIG_API), id + ": its pom must depend on " + CONFIG_API);
            String moduleInfo = uncommented(module.resolve("src/main/java/module-info.java"));
            assertFalse(REQUIRES_RAVEL.matcher(moduleInfo).find(), id + ": its module-info must not require Ravel's");
            assertTrue(REQUIRES_CONFIG_API.matcher(moduleInfo).find(),
                    id + ": its module-info must require org.eclipse.microprofile.config transitively");

            String codegen = catalog.getProperty(id + ".codegen");
            if (codegen != null) {
                assertEquals(List.of(), dependencies(module(codegen).resolve("pom.xml")).stream()
                                .filter(implementations::contains).toList(),
                        codegen + " must bring the codegen of no implementation of " + CAPABILITY);
            }

            List<String> required = csv(catalog.getProperty(id + ".requires-extensions"));
            assertTrue(required.contains(CAPABILITY), id + ": its requires-extensions must name " + CAPABILITY);
            assertEquals(List.of(), required.stream().filter(KnownExtensions::isConfigImplementation).toList(),
                    id + ": its requires-extensions must name the capability, not an implementation");
            checked.add(id);
        }
        assertEquals(List.of("fault-tolerance-heisenberg", "health-knock", "jwt-cervantes", "metrics-dirac",
                "openapi-grimm", "rest-client-cyrano", "telemetry-humboldt"), checked);
    }

    /** The artifactIds of the extensions implementing the capability, and of their codegen bundles. */
    private static Set<String> implementationArtifacts(Properties catalog) {
        Set<String> artifacts = new TreeSet<>();
        for (String key : catalog.stringPropertyNames()) {
            if (key.endsWith(".implements") && csv(catalog.getProperty(key)).contains(CAPABILITY)) {
                String id = key.substring(0, key.length() - ".implements".length());
                artifacts.add(catalog.getProperty(id + ".artifactId"));
                if (catalog.getProperty(id + ".codegen") != null) {
                    artifacts.add(catalog.getProperty(id + ".codegen"));
                }
            }
        }
        assertFalse(artifacts.isEmpty(), "no extension implements " + CAPABILITY);
        return artifacts;
    }

    private static List<String> microProfileExtensions(Properties catalog) {
        return catalog.stringPropertyNames().stream()
                .filter(key -> key.endsWith(".family") && "microprofile".equals(catalog.getProperty(key)))
                .map(key -> key.substring(0, key.length() - ".family".length()))
                .filter(id -> !csv(catalog.getProperty(id + ".implements")).contains(CAPABILITY))
                .filter(id -> !READ_NO_CONFIGURATION.contains(id))
                .sorted()
                .toList();
    }

    private static Path module(String artifactId) throws IOException {
        try (var modules = Files.walk(EXTENSIONS, 2)) {
            List<Path> found = modules.filter(p -> p.getFileName().toString().equals(artifactId)).toList();
            assertFalse(found.isEmpty(), artifactId + " is no module of " + EXTENSIONS);
            return found.getFirst();
        }
    }

    private static List<String> csv(String value) {
        return value == null ? List.of() : List.of(value.split("\\s*,\\s*"));
    }

    private static String uncommented(Path source) throws IOException {
        return Files.readString(source).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }

    /** The artifactIds of the project's own dependencies, not of its dependency management nor of its plugins. */
    private static List<String> dependencies(Path pom) throws IOException {
        return ExtensionCatalogTest.texts(pom, DEPENDENCY_ARTIFACT_ID::equals).stream().map(Map.Entry::getValue).toList();
    }
}

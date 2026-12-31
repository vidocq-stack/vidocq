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
package io.vidocq.jakartaee.bodoni.tck;

import io.vidocq.jakartaee.ibarra.arquillian.PagesConfiguration;
import io.vidocq.jakartaee.ibarra.arquillian.PagesContainer;
import java.io.File;
import java.io.InputStream;
import java.lang.module.Configuration;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor.Requires;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pins the {@code arquillian.xml} of the Tags TCK runner: the Ibarra container and the three adapter
 * properties decided for the suite, and that the adapter accepts them on this module's test class path.
 */
class ArquillianConfigurationTest {
    private static final String ARQUILLIAN_NAMESPACE = "http://jboss.org/schema/arquillian";

    private static final String APPLICATION_LIBRARIES = "io.vidocq.jakartaee.bodoni.core,io.vidocq.jakartaee.bodoni.peano,jakarta.servlet.jsp.jstl,com.h2database";
    private static final String JDK_MODULES = "java.sql,java.naming,java.net.http,jdk.localedata";
    private static final String APPLICATION_OPENS = "com.sun.ts.tests.jstl.common.resources";
    private static final Pattern HOST_REQUIRES = Pattern.compile("requires\\s+([\\w.]+);");

    @Test
    void declaresTheDecidedContainerProperties() throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        Element root;
        try (InputStream xml = ArquillianConfigurationTest.class.getClassLoader().getResourceAsStream("arquillian.xml")) {
            assertNotNull(xml, "arquillian.xml is not on the test class path");
            root = factory.newDocumentBuilder().parse(xml).getDocumentElement();
        }

        NodeList containers = root.getElementsByTagNameNS(ARQUILLIAN_NAMESPACE, "container");
        assertEquals(1, containers.getLength());
        var container = (Element) containers.item(0);
        assertEquals("ibarra", container.getAttribute("qualifier"));
        assertEquals("true", container.getAttribute("default"));

        var properties = new LinkedHashMap<String, String>();
        NodeList nodes = container.getElementsByTagNameNS(ARQUILLIAN_NAMESPACE, "property");
        for (int i = 0; i < nodes.getLength(); i++) {
            var property = (Element) nodes.item(i);
            properties.put(property.getAttribute("name"), property.getTextContent().trim());
        }
        assertEquals(Map.of(
                "applicationLibraries", APPLICATION_LIBRARIES,
                "jdkModules", JDK_MODULES,
                "applicationOpens", APPLICATION_OPENS), properties);
    }

    /**
     * The server boot layer is limited to what the host and Chappe require, plus {@code jdkModules}: the
     * application layer can only read a JDK module found there. A module the host stops requiring has to be
     * declared, or no deployment starts.
     */
    @Test
    void theServerBootLayerHoldsEveryJdkModuleOfTheApplicationLibraries() throws Exception {
        var modules = explicitModulesOfTheTestClassPath();
        var roots = new HashSet<>(Set.of(JDK_MODULES.split(",")));
        roots.add("io.vidocq.transport.chappe.core");
        try (InputStream host = PagesContainer.class.getResourceAsStream("host/module-info.java")) {
            assertNotNull(host, "the adapter has no host descriptor");
            HOST_REQUIRES.matcher(new String(host.readAllBytes(), StandardCharsets.UTF_8)).results()
                    .forEach(match -> roots.add(match.group(1)));
        }
        var bootLayer = Configuration.empty().resolve(finder(modules), ModuleFinder.ofSystem(), roots).modules()
                .stream().map(ResolvedModule::name).collect(Collectors.toSet());

        var jdk = ModuleFinder.ofSystem();
        var missing = new TreeSet<String>();
        for (String library : APPLICATION_LIBRARIES.split(",")) {
            var module = modules.get(library);
            if (module == null) {
                continue; // an automatic module (H2) declares no requires
            }
            module.descriptor().requires().stream()
                    .filter(requires -> !requires.modifiers().contains(Requires.Modifier.STATIC))
                    .map(Requires::name)
                    .filter(name -> jdk.find(name).isPresent() && !bootLayer.contains(name))
                    .forEach(name -> missing.add(library + " requires " + name));
        }
        assertEquals(Set.of(), missing);
    }

    private static Map<String, ModuleReference> explicitModulesOfTheTestClassPath() {
        var modules = new LinkedHashMap<String, ModuleReference>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            try {
                ModuleFinder.of(Path.of(entry)).findAll().stream()
                        .filter(module -> !module.descriptor().isAutomatic())
                        .forEach(module -> modules.putIfAbsent(module.descriptor().name(), module));
            } catch (FindException _) {
                // A class path entry that is not a module: nothing the server layers would resolve.
            }
        }
        return modules;
    }

    private static ModuleFinder finder(Map<String, ModuleReference> modules) {
        return new ModuleFinder() {
            @Override
            public Optional<ModuleReference> find(String name) {
                return Optional.ofNullable(modules.get(name));
            }

            @Override
            public Set<ModuleReference> findAll() {
                return Set.copyOf(modules.values());
            }
        };
    }

    @Test
    void decidedPropertiesValidateOnTheTestClassPath() {
        var configuration = new PagesConfiguration();
        configuration.setApplicationLibraries(APPLICATION_LIBRARIES);
        configuration.setJdkModules(JDK_MODULES);
        configuration.setApplicationOpens(APPLICATION_OPENS);

        assertDoesNotThrow(configuration::validate);
        // validate() checks the names only; setup() also resolves each library on the test class path.
        var container = new PagesContainer();
        assertDoesNotThrow(() -> container.setup(configuration));
    }
}

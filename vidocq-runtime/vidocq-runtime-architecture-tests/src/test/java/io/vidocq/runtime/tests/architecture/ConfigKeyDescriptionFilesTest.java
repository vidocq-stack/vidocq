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
package io.vidocq.runtime.tests.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import io.vidocq.runtime.config.keys.KeyCatalog;
import io.vidocq.runtime.config.keys.KeyDescriptions;
import io.vidocq.runtime.config.keys.ValueProblem;
import io.vidocq.runtime.spi.VidocqExtension;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The descriptions of configuration keys the runtime modules ship, {@code META-INF/vidocq/config-user-keys.properties}
 * (Vidocq/vidocq#908). {@code vidocq doctor} reads them from the jars of an application, so a wrong line warns users
 * falsely: each file must read without a problem, alone and with the others, and the files together must describe what
 * the applications of this repository write.
 *
 * <p>Nothing here checks that a file follows the code that reads the keys: its author does.
 */
class ConfigKeyDescriptionFilesTest {

    /** The modules whose code reads configuration, by the path of their folder under {@code vidocq-runtime}. */
    private static final List<String> DESCRIBING_MODULES = List.of(
            "vidocq-runtime-core",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-chappe-webserver-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-devconsole-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-flyway-migration-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-liquibase-migration-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-migration-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-core/vidocq-runtime-cassini-rest-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-foy-servlet-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-foy-websocket-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-mansart-data-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-mansart-pool-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/"
                    + "vidocq-runtime-mansart-transactions-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-naming-extension",
            "vidocq-runtime-extensions/vidocq-runtime-extensions-jakartaee-web/vidocq-runtime-noether-persistence-units");

    /** Keys the tests of this repository write for themselves: no module of the runtime reads them. */
    private static final String TEST_OWNED = "vidocq.test.";

    private static final Set<String> APPLICATION_FILES =
            Set.of("vidocq.properties", "application.properties", "microprofile-config.properties");

    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("target", "node_modules", ".git");

    /** The {@code vidocq-runtime} folder: the parent of this module's folder, where Surefire runs. */
    private static Path runtimeRoot() {
        return Path.of("").toAbsolutePath().getParent();
    }

    private static List<Path> files(Path root, Predicate<Path> wanted) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return SKIPPED_DIRECTORIES.contains(String.valueOf(dir.getFileName()))
                            ? FileVisitResult.SKIP_SUBTREE
                            : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (wanted.test(file)) {
                        found.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        found.sort(null);
        return found;
    }

    private static List<Path> descriptionFiles() {
        return files(runtimeRoot(), file -> file.toString().contains("/src/main/resources/")
                && file.endsWith(KeyCatalog.WRITTEN));
    }

    private static KeyDescriptions read(Path file) {
        try {
            return KeyDescriptions.read(runtimeRoot().relativize(file).toString(), Files.readString(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static KeyCatalog catalog(List<Path> files) {
        return KeyCatalog.of(files.stream()
                .map(file -> new KeyCatalog.Jar(read(file), KeyDescriptions.none()))
                .toList());
    }

    private static KeyCatalog union() {
        return catalog(descriptionFiles());
    }

    @Test
    void everyModuleThatReadsConfigurationShipsItsDescriptions() {
        List<String> shipped = descriptionFiles().stream()
                .map(file -> runtimeRoot().relativize(file).toString().replaceFirst("/src/main/resources/.*", ""))
                .toList();

        assertEquals(DESCRIBING_MODULES.stream().sorted().toList(), shipped.stream().sorted().toList());
    }

    @TestFactory
    Stream<DynamicTest> eachFileReadsWithoutAProblem() {
        return descriptionFiles().stream().map(file -> dynamicTest(runtimeRoot().relativize(file).toString(), () -> {
            assertEquals(List.of(), read(file).problems());
            // Alone too: an application may have this jar without the others.
            assertEquals(List.of(), catalog(List.of(file)).problems());
            String text = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(text.contains("SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later"),
                    "the licence header, in comment lines");
        }));
    }

    @Test
    void theFilesAgreeWithOneAnother() {
        assertEquals(List.of(), union().problems());
    }

    @Test
    void everyKeyHasATypeItsReaderAcceptsAndALineOfDocumentation() {
        List<String> undocumented = union().keys().stream()
                .filter(description -> description.doc().isEmpty())
                .map(description -> description.key().text())
                .toList();

        assertEquals(List.of(), undocumented);
    }

    @Test
    void everyKeyTheApplicationsOfTheRepositoryWriteIsDescribedAndTheirValuesPass() {
        KeyCatalog catalog = union();
        List<Path> applicationFiles = files(runtimeRoot(),
                file -> APPLICATION_FILES.contains(file.getFileName().toString())
                        && file.toString().contains("/src/"));
        assertTrue(applicationFiles.size() > 10, applicationFiles::toString);
        List<String> wrong = new ArrayList<>();
        for (Path file : applicationFiles) {
            check(catalog, runtimeRoot().relativize(file).toString(), load(file), wrong);
        }

        assertEquals(List.of(), wrong);
    }

    @Test
    void everyKeyAnExtensionWritesIntoANewProjectIsDescribed() {
        KeyCatalog catalog = union();
        List<String> wrong = new ArrayList<>();
        int snippets = 0;
        for (Path file : files(runtimeRoot(), f -> f.endsWith("src/main/resources/META-INF/vidocq/extension.properties"))) {
            Properties descriptor = load(file);
            for (String name : new TreeSet<>(descriptor.stringPropertyNames())) {
                String line = descriptor.getProperty(name).replaceFirst("^#", "");
                if (name.startsWith("config.") && line.startsWith("vidocq.") && line.contains("=")) {
                    Properties written = new Properties();
                    load(new StringReader(line.replace("{app}", "demo")), written);
                    check(catalog, runtimeRoot().relativize(file).toString(), written, wrong);
                    snippets++;
                }
            }
        }

        assertTrue(snippets > 0, "no configuration line found in any extension.properties");
        assertEquals(List.of(), wrong);
    }

    @Test
    void everyKeyAnExtensionDeclaresForTheStartupAuditIsDescribed() {
        KeyCatalog catalog = union();
        List<String> undescribed = new ArrayList<>();
        for (VidocqExtension extension : ServiceLoader.load(VidocqExtension.class)) {
            extension.configKeys().stream()
                    .filter(key -> !key.endsWith("*"))
                    .filter(key -> catalog.describe(key).isEmpty())
                    .forEach(key -> undescribed.add(extension.getClass().getSimpleName() + ": " + key));
        }
        coreKeys().stream()
                .filter(key -> catalog.describe(key).isEmpty())
                .forEach(key -> undescribed.add("core: " + key));

        assertEquals(List.of(), undescribed);
    }

    /** Keys no application file of the repository writes, one for each shape of pattern, with what the runtime takes. */
    @Test
    void theShapesOfTheKeysMatchWhatTheRuntimeAccepts() {
        KeyCatalog catalog = union();
        TreeMap<String, String> accepted = new TreeMap<>();
        accepted.put("vidocq.chappe.listeners", "default,admin");
        accepted.put("vidocq.chappe.listener.admin.port", "9090");
        accepted.put("vidocq.chappe.listener.admin.tls.client-auth", "Required");
        accepted.put("vidocq.chappe.listener.admin.hsts.max-age", "P365D");
        accepted.put("vidocq.chappe.listener.admin.proxy.headers", "X-Forwarded");
        accepted.put("vidocq.https.port", "0");
        accepted.put("vidocq.http.insecure-requests", "redirect");
        accepted.put("vidocq.http.mount.api.type", "restful");
        accepted.put("vidocq.http.mount.app.type", "servlet");
        accepted.put("vidocq.http.mount.ws.type", "websocket");
        accepted.put("vidocq.http.mount.api.include-packages", "com.acme.api,com.acme.health");
        accepted.put("vidocq.http.mount.app.session-timeout", "60");
        accepted.put("vidocq.pool.validation", "on_borrow");
        accepted.put("vidocq.pool.audit.leakDetectionThreshold", "PT30S");
        accepted.put("vidocq.persistence.\"com.acme.ledger\".datasource", "audit");
        accepted.put("vidocq.persistence.ledger.transaction-type", "resource_local");
        accepted.put("vidocq.persistence.ledger.properties.jakarta.persistence.lock.timeout", "1000");
        accepted.put("vidocq.naming.comp/env/jdbc/orders", "javax.sql.DataSource @Named(\"orders\")");
        accepted.put("vidocq.servlet.users.chef.roles", "chef,cook");
        accepted.put("vidocq.migration.engine", "liquibase");
        accepted.put("vidocq.migration.locations", "classpath:db/migration");
        accepted.put("vidocq.migration.audit.cleanDisabled", "false");
        accepted.put("vidocq.startup.report", "Detailed");
        accepted.put("vidocq.dev.continuousTesting", "paused");
        accepted.put("vidocq.dev.postgres.port", "55432");
        accepted.put("vidocq.dev.postgres.audit.port", "55433");
        List<String> wrong = new ArrayList<>();
        Properties written = new Properties();
        written.putAll(accepted);
        check(catalog, "shapes", written, wrong);

        assertEquals(List.of(), wrong);
        assertEquals(1, catalog.check("vidocq.pool.audit.maxSize", "ten").size());
        assertEquals(1, catalog.check("vidocq.http.mount.api.type", "cassini").size());
        assertEquals(1, catalog.check("vidocq.servlet.rotate-session-id-on-login", "yes").size());
    }

    private static Set<String> coreKeys() {
        try {
            Field field = Class.forName("io.vidocq.runtime.core.VidocqBootstrap").getDeclaredField("CORE_CONFIG_KEYS");
            field.setAccessible(true);
            return ((Set<?>) field.get(null)).stream().map(String.class::cast)
                    .collect(java.util.stream.Collectors.toCollection(TreeSet::new));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void check(KeyCatalog catalog, String origin, Properties written, List<String> wrong) {
        for (String name : new TreeSet<>(written.stringPropertyNames())) {
            // A key of a profile, %dev.vidocq.x, is the key it overrides.
            String key = name.startsWith("%") ? name.substring(name.indexOf('.') + 1) : name;
            if (!key.startsWith("vidocq.") || key.startsWith(TEST_OWNED)) {
                continue;
            }
            if (catalog.describe(key).isEmpty()) {
                wrong.add(origin + ": " + key + " is described by no file");
            }
            for (ValueProblem problem : catalog.check(key, written.getProperty(name))) {
                wrong.add(origin + ": " + key + "=" + problem.value() + " " + problem.message());
            }
        }
    }

    private static Properties load(Path file) {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            load(in, properties);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return properties;
    }

    private static void load(Reader in, Properties into) {
        try {
            into.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

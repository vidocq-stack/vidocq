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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an extension with a dev service needs besides its own dependency, so that the application gets its database,
 * Keycloak or collector without a step of its own (BUG-20261031-05, -06, -07):
 * <ul>
 *   <li>the provider among {@code vidocq-runtime-maven-plugin}'s dependencies, where {@code vidocq dev} and
 *       {@code vidocq test} discover it;</li>
 *   <li>the provider and {@code vidocq-runtime-devservices-junit} in test scope, which start it under a plain
 *       {@code mvn test}: Surefire never sees the plugin's dependencies. Not for a service no test needs, which
 *       says so with {@code devservice.in-tests = false} (Telemetry's collector);</li>
 *   <li>for the pool, the JDBC driver the PostgreSQL dev service starts on.</li>
 * </ul>
 * None of them for the pool when the project is on another database: it declares the driver of another one (the
 * repackaged H2 included), or its configuration gives the pool the URL of another one ({@link #served}).
 * {@code vidocq extension add}, {@code vidocq create} and {@code vidocq doctor --fix} write them; {@code vidocq doctor}
 * and {@code vidocq:checkpom} say which one is missing.
 */
public final class DevServiceWiring {

    private static final String RUNTIME_GROUP = "io.vidocq.runtime";

    /** The plugin whose dependencies {@code vidocq dev} and {@code vidocq test} discover providers in. */
    public static final ExtensionCoordinate PLUGIN = new ExtensionCoordinate(RUNTIME_GROUP, "vidocq-runtime-maven-plugin");

    /** The JUnit host, which starts the providers of the test class path under {@code mvn test}. */
    public static final ExtensionCoordinate JUNIT_HOST =
            new ExtensionCoordinate(RUNTIME_GROUP, "vidocq-runtime-devservices-junit");

    private static final String TEST = "test";
    private static final String RUNTIME = "runtime";
    private static final String PARENT_VERSION = "${project.parent.version}";

    private static final String POSTGRESQL = "postgresql";

    /** The JDBC drivers a project may declare: one of them other than the dev service's says another database. */
    private static final List<ExtensionCoordinate> JDBC_DRIVERS = List.of(
            new ExtensionCoordinate("org.postgresql", POSTGRESQL),
            new ExtensionCoordinate("com.h2database", "h2"),
            new ExtensionCoordinate("io.vidocq.runtime.extensions.repackaged", "vidocq-runtime-h2-repackaged"),
            new ExtensionCoordinate("io.vidocq.runtime.extensions.module.repackaged",
                    "vidocq-runtime-h2-module-repackaged"),
            new ExtensionCoordinate("org.hsqldb", "hsqldb"),
            new ExtensionCoordinate("org.mariadb.jdbc", "mariadb-java-client"),
            new ExtensionCoordinate("com.mysql", "mysql-connector-j"),
            new ExtensionCoordinate("mysql", "mysql-connector-java"),
            new ExtensionCoordinate("com.oracle.database.jdbc", "ojdbc11"),
            new ExtensionCoordinate("com.oracle.database.jdbc", "ojdbc17"),
            new ExtensionCoordinate("com.microsoft.sqlserver", "mssql-jdbc"),
            new ExtensionCoordinate("org.apache.derby", "derby"));

    /** The URL of the default pool, which the PostgreSQL dev service sets unless it names another database. */
    private static final String POOL_URL = "vidocq.pool.url";
    /** The files the dev service reads the URLs from, as {@code ApplicationFiles.allOf} of the dev host does. */
    private static final List<String> CONFIG_FILES = List.of("src/main/resources/vidocq.properties",
            "src/main/resources/application.properties", "conf/vidocq.properties");
    /** The names of the other datasources the PostgreSQL dev service starts a database for. */
    private static final String NAMED_DATASOURCES = "vidocq.dev.postgres.datasources";
    private static final Pattern JDBC_NAME = Pattern.compile("[a-z0-9_-]+");

    private static final Pattern BOM_VERSION = Pattern.compile(
            "<artifactId>vidocq-runtime-bom</artifactId>\\s*<version>([^<]+)</version>");

    private DevServiceWiring() {}

    /**
     * What a project declares that the checks read.
     *
     * @param plugin the dependencies of {@code vidocq-runtime-maven-plugin} in the project build
     * @param scopes the scope of each project dependency, {@code compile} when it names none
     */
    public record Declared(List<ExtensionCoordinate> plugin, Map<ExtensionCoordinate, String> scopes) {

        public Declared {
            plugin = List.copyOf(plugin);
            scopes = Map.copyOf(scopes);
        }

        /** What {@code pom} declares itself, without what a parent adds. */
        public static Declared of(String pom) {
            return new Declared(PomDependencies.pluginDependencies(pom, PLUGIN), PomDependencies.scopes(pom));
        }
    }

    /** The JDBC driver of a dev service: its coordinate and the version written with it. */
    private record Driver(ExtensionCoordinate coordinate, String version) {

        static Optional<Driver> of(String id) {
            return KnownExtensions.devServiceDriver(id).map(gav -> {
                String[] parts = gav.split(":", -1);
                if (parts.length != 3) {
                    throw new IllegalStateException(id + ": devservice.driver is not groupId:artifactId:version");
                }
                return new Driver(new ExtensionCoordinate(parts[0], parts[1]), parts[2]);
            });
        }
    }

    /** The dev service provider of extension {@code id}, from its descriptor; empty for most extensions. */
    public static Optional<ExtensionCoordinate> provider(String id) {
        return KnownExtensions.devService(id);
    }

    /**
     * What each of {@code ids} with a dev service lacks in {@code declared}, one line per piece, in the order of
     * {@code ids}: the provider on the plugin, the test-scope pair, the driver.
     */
    public static List<String> missing(Collection<String> ids, Declared declared) {
        List<String> lines = new ArrayList<>();
        for (String id : ids) {
            Optional<ExtensionCoordinate> provider = provider(id);
            if (provider.isEmpty() || onAnotherDatabase(id, declared)) {
                continue;
            }
            String artifact = provider.get().artifactId();
            if (!declared.plugin().contains(provider.get())) {
                lines.add(id + ": " + artifact + " is not in the <dependencies> of " + PLUGIN.artifactId()
                        + ", so vidocq dev and vidocq test start no dev service for it");
            }
            if (KnownExtensions.devServiceInTests(id) && (!TEST.equals(declared.scopes().get(provider.get()))
                    || !TEST.equals(declared.scopes().get(JUNIT_HOST)))) {
                lines.add(id + ": " + JUNIT_HOST.artifactId() + " and " + artifact + " are not both in test scope,"
                        + " so a plain mvn test starts no dev service for it");
            }
            Driver.of(id).filter(driver -> !declared.scopes().containsKey(driver.coordinate()))
                    .ifPresent(driver -> lines.add(id + ": no JDBC driver, and the dev service needs "
                            + driver.coordinate() + " (runtime scope)"));
        }
        return lines;
    }

    /**
     * Writes what {@link #missing} reports for {@code ids}. {@code runtimeVersion} versions the test dependencies,
     * none when {@code null} (the BOM does); the plugin's dependencies always carry one, the parent's version when
     * the parent is {@code vidocq-runtime-parent}, as Maven versions no plugin dependency from a BOM.
     */
    public static PomEditor.Result wire(String pom, Collection<String> ids, String runtimeVersion, Reporter reporter) {
        return wire(pom, ids, new Versions(runtimeVersion, pluginDependencyVersion(pom, runtimeVersion),
                pluginVersion(pom, runtimeVersion)), reporter);
    }

    /**
     * {@link #wire(String, Collection, String, Reporter)} in a project whose parents are read: the BOM, or the
     * management of the plugin, may be in one of them (BUG-20261205-82).
     */
    static PomEditor.Result wire(String pom, Collection<String> ids, PomChain poms, String defaultRuntimeVersion,
                                 Reporter reporter) {
        String dependency = ApplicationDoctor.dependencyVersion(poms, defaultRuntimeVersion);
        String onPlugin = PomDependencies.runtimeVersion(pom).isPresent() ? PARENT_VERSION
                : Objects.requireNonNullElseGet(dependency,
                        () -> poms.runtimeVersion().or(poms::vidocqVersion).orElse(defaultRuntimeVersion));
        boolean managed = poms.managesPluginVersion() && poms.managesPluginExtensions();
        return wire(pom, ids, new Versions(dependency, onPlugin, managed ? null : onPlugin), reporter);
    }

    /**
     * What the wiring writes, none when {@code null}.
     *
     * @param dependency       the version of a dependency of the project
     * @param pluginDependency the version of a dependency of the plugin
     * @param plugin           the version of the plugin, then a build extension
     */
    private record Versions(String dependency, String pluginDependency, String plugin) {}

    private static PomEditor.Result wire(String pom, Collection<String> ids, Versions versions, Reporter reporter) {
        String edited = pom;
        for (String id : ids) {
            Optional<ExtensionCoordinate> provider = provider(id);
            if (provider.isPresent() && !onAnotherDatabase(id, Declared.of(edited))) {
                edited = wireOne(edited, id, provider.get(), versions, reporter);
            }
        }
        return new PomEditor.Result(edited, !edited.equals(pom));
    }

    /** {@link #wire} for the extension {@code id}, whose dev service is {@code provider}. */
    private static String wireOne(String pom, String id, ExtensionCoordinate provider, Versions versions,
                                  Reporter reporter) {
        List<String> wrote = new ArrayList<>();
        PomEditor.Result onPlugin = PomEditor.addPluginDependency(pom, PLUGIN, provider,
                versions.pluginDependency(), versions.plugin());
        if (onPlugin.changed()) {
            wrote.add("on " + PLUGIN.artifactId());
        }
        String edited = onPlugin.pom();
        if (KnownExtensions.devServiceInTests(id)) {
            PomEditor.Result host = PomEditor.add(edited, JUNIT_HOST, versions.dependency(), TEST);
            PomEditor.Result inTests = PomEditor.add(host.pom(), provider, versions.dependency(), TEST);
            if (host.changed() || inTests.changed()) {
                wrote.add("in test scope with " + JUNIT_HOST.artifactId());
            }
            edited = inTests.pom();
        }
        edited = withDriver(edited, id, provider, reporter);
        if (!wrote.isEmpty()) {
            reporter.success("Wired " + provider.artifactId(), String.join(", ", wrote));
        }
        return edited;
    }

    /** {@code pom} with the JDBC driver of the dev service of {@code id}, when it has one, in runtime scope. */
    private static String withDriver(String pom, String id, ExtensionCoordinate provider, Reporter reporter) {
        Optional<Driver> driver = Driver.of(id);
        if (driver.isEmpty()) {
            return pom;
        }
        PomEditor.Result added = PomEditor.add(pom, driver.get().coordinate(), driver.get().version(), RUNTIME);
        if (added.changed()) {
            reporter.success("Added " + driver.get().coordinate(),
                    "the JDBC driver of the " + provider.artifactId() + " dev service");
        }
        return added.pom();
    }

    /**
     * Takes away the provider of {@code removedId} unless one of {@code remainingIds} has the same, and the JUnit
     * host when none of them has a dev service that starts under {@code mvn test}. The driver stays: the application
     * may query the database itself.
     */
    public static PomEditor.Result unwire(String pom, String removedId, Collection<String> remainingIds,
                                          Reporter reporter) {
        Optional<ExtensionCoordinate> provider = provider(removedId);
        if (provider.isEmpty()) {
            return new PomEditor.Result(pom, false);
        }
        String edited = pom;
        if (remainingIds.stream().noneMatch(id -> provider(id).equals(provider))) {
            edited = PomEditor.removePluginDependency(edited, PLUGIN, provider.get()).pom();
            edited = PomEditor.remove(edited, provider.get()).pom();
        }
        if (remainingIds.stream().noneMatch(id -> provider(id).isPresent() && KnownExtensions.devServiceInTests(id))) {
            edited = PomEditor.remove(edited, JUNIT_HOST).pom();
        }
        if (!edited.equals(pom)) {
            reporter.success("Unwired " + provider.get().artifactId(), "its extension is gone");
            Driver.of(removedId).filter(d -> PomDependencies.contains(pom, d.coordinate()))
                    .ifPresent(d -> reporter.note("↳ " + d.coordinate() + " stays: remove it if nothing else"
                            + " connects to the database."));
        }
        return new PomEditor.Result(edited, !edited.equals(pom));
    }

    /**
     * {@code ids} without those whose dev service would not start with the application's {@code config}, the entries
     * of its {@code vidocq.properties}: the PostgreSQL dev service of the pool when {@value #POOL_URL}, and the URL of
     * each datasource {@value #NAMED_DATASOURCES} names, is a {@code jdbc:} URL of another database, as the dev service
     * itself decides ("not started: vidocq.pool.url is jdbc:h2, not PostgreSQL", BUG-20270101-13). A URL it cannot
     * read, with a {@code ${…}} or no name after {@code jdbc:}, keeps the dev service, and so does a profile
     * ({@code %dev.vidocq.pool.url}) that names PostgreSQL.
     */
    public static List<String> served(Collection<String> ids, Map<String, String> config) {
        return served(ids, List.of(config));
    }

    /**
     * {@link #served(Collection, Map)} for the project in {@code projectDir}, reading every file the dev service
     * reads: {@code vidocq.properties} and {@code application.properties} of {@code src/main/resources}, and the
     * {@code conf/vidocq.properties} of the directory {@code vidocq dev} starts in. A PostgreSQL URL in any of them
     * keeps the dev service; so does a file it cannot read.
     */
    public static List<String> served(Collection<String> ids, Path projectDir) {
        List<Map<String, String>> files = new ArrayList<>();
        for (String name : CONFIG_FILES) {
            Path file = projectDir.resolve(name);
            try {
                if (Files.isRegularFile(file)) {
                    files.add(PropertiesText.entries(ConfigFileText.read(file)));
                }
            } catch (IOException _) {
                return List.copyOf(ids);
            }
        }
        return served(ids, files);
    }

    private static List<String> served(Collection<String> ids, List<Map<String, String>> files) {
        boolean elsewhere = everyDatasourceElsewhere(files);
        return ids.stream().filter(id -> Driver.of(id).isEmpty() || !elsewhere).toList();
    }

    private static boolean everyDatasourceElsewhere(List<Map<String, String>> files) {
        Set<String> keys = new LinkedHashSet<>(List.of(POOL_URL));
        for (String names : values(files, NAMED_DATASOURCES)) {
            for (String name : names.split(",", -1)) {
                String trimmed = name.strip();
                if (!trimmed.isEmpty() && !trimmed.contains(".")) {
                    keys.add("vidocq.pool." + trimmed + ".url");
                }
            }
        }
        return keys.stream().allMatch(key -> {
            List<String> urls = values(files, key);
            return !urls.isEmpty() && urls.stream().allMatch(DevServiceWiring::anotherDatabase);
        });
    }

    /** The values {@code files} give {@code key}, that of each profile ({@code %dev.key}) included. */
    private static List<String> values(List<Map<String, String>> files, String key) {
        return files.stream().flatMap(file -> file.entrySet().stream())
                .filter(entry -> withoutProfile(entry.getKey()).equals(key))
                .map(Map.Entry::getValue).toList();
    }

    private static String withoutProfile(String key) {
        int dot = key.indexOf('.');
        return key.startsWith("%") && dot > 0 ? key.substring(dot + 1) : key;
    }

    /**
     * Whether {@code url} is a readable {@code jdbc:} URL that is not PostgreSQL's, nor a wrapper driver's in front of
     * it ({@code jdbc:otel:postgresql:}); Testcontainers' {@code jdbc:tc:} starts a container of its own.
     */
    static boolean anotherDatabase(String url) {
        if (url == null) {
            return false;
        }
        String[] parts = url.strip().toLowerCase(Locale.ROOT).split(":", 4);
        if (parts.length < 3 || !"jdbc".equals(parts[0]) || !JDBC_NAME.matcher(parts[1]).matches()
                || url.contains("${")) {
            return false;
        }
        boolean postgres = POSTGRESQL.equals(parts[1]) || (!"tc".equals(parts[1]) && POSTGRESQL.equals(parts[2]));
        return !postgres;
    }

    /** Whether the project declares a JDBC driver other than the one the dev service of {@code id} starts on. */
    private static boolean onAnotherDatabase(String id, Declared declared) {
        return Driver.of(id).map(own -> JDBC_DRIVERS.stream()
                        .filter(driver -> !driver.equals(own.coordinate()))
                        .anyMatch(declared.scopes()::containsKey))
                .orElse(false);
    }

    /** The version of a plugin dependency: the parent's under {@code vidocq-runtime-parent}, else the runtime's. */
    private static String pluginDependencyVersion(String pom, String runtimeVersion) {
        if (PomDependencies.runtimeVersion(pom).isPresent()) {
            return PARENT_VERSION;
        }
        if (runtimeVersion != null) {
            return runtimeVersion;
        }
        Matcher bom = BOM_VERSION.matcher(pom);
        return bom.find() ? bom.group(1).strip() : null;
    }

    /** The version of a plugin the pom declares for the first time: none when the runtime parent manages it. */
    private static String pluginVersion(String pom, String runtimeVersion) {
        return PomDependencies.runtimeVersion(pom).isPresent() ? null : pluginDependencyVersion(pom, runtimeVersion);
    }
}

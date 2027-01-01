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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The health of a Vidocq project, read from its sources so it works before a compile: the codegen bundle of each
 * extension, the Vauban indexer, the {@code module-info.java} directives the extensions need, the Maven the wrapper
 * runs and the HTTP port (Vidocq/vidocq#339), and what the project needs to start at all, which a project
 * {@code vidocq create} did not write lacks ({@link ApplicationDoctor}). {@code vidocq doctor} and
 * {@code vidocq:doctor} both run it after the environment checks of {@link Diagnostics}, and {@link #fix} repairs what it can: the edits of
 * {@code vidocq extension add}, made for the extensions already there. Where the plugin wires the codegen bundles
 * itself ({@link PomDependencies#codegenWiredByPlugin}), a missing path is not one to add.
 *
 * <p>It reads what the project declares, not the effective model: {@code vidocq:checkpom} and
 * {@code vidocq:check-module-info} keep checking the build itself, with what Maven resolves.</p>
 */
public final class ProjectDoctor {

    /** Declared first: {@link #PINNED_MAVEN_VERSION} reads it at class initialization. */
    private static final Pattern MAVEN_DISTRIBUTION = Pattern.compile("apache-maven-(\\d[^/]*?)-bin\\.zip");

    /** The Maven the wrapper of a created project runs, which Vidocq is built and tested with. */
    public static final String PINNED_MAVEN_VERSION = mavenVersion(ProjectScaffolder.wrapperProperties())
            .orElseThrow(() -> new IllegalStateException("the tooling's maven-wrapper.properties names no Maven"));

    /** The port Chappe's default listener takes when the configuration names none. */
    static final int DEFAULT_HTTP_PORT = 8080;

    private static final String CONFIG_CHECK = "Config implementation";
    private static final String CODEGEN_CHECK = "Codegen bundles";
    private static final String INDEXER_CHECK = "Vauban indexer";
    private static final String GENERATE_CHECK = "Dependency codegen";
    private static final String MODULE_CHECK = "Module directives";
    private static final String DEV_SERVICES_CHECK = "Dev services";
    private static final String MAVEN_CHECK = "Maven version";
    private static final String PORT_CHECK = "HTTP port";
    private static final String JWT_CHECK = "JWT verification";
    private static final String REQUIRED_CHECK = "Required extensions";
    static final String COORDINATES_CHECK = CoordinatesMigration.CHECK;
    private static final String JWT = "jwt-cervantes";
    private static final String CRAC = "crac";
    private static final String CRAC_CHECK = "CRaC";
    /** The keys MicroProfile JWT verifies a token's signature with: without one, it accepts none. */
    private static final List<String> JWT_KEYS = List.of("mp.jwt.verify.publickey", "mp.jwt.verify.publickey.location");

    private static final String POM_XML = "pom.xml";
    private static final String WRAPPER_PROPERTIES = ".mvn/wrapper/maven-wrapper.properties";
    private static final String MODULE_INFO = ApplicationDoctor.MODULE_INFO;
    private static final String RESOURCES = "src/main/resources";
    private static final String CLASSES = "target/classes";
    static final ExtensionCoordinate INDEXER =
            new ExtensionCoordinate("io.vidocq.runtime", "vidocq-runtime-core-codegen");
    private static final String PORT_KEY = "vidocq.http.port";
    private static final String LISTENER_PORT_KEY = "vidocq.chappe.listener.default.port";

    private ProjectDoctor() {}

    /**
     * What the checks read from a project.
     *
     * @param pom                the {@code pom.xml}
     * @param moduleInfo         {@code src/main/java/module-info.java}, or {@code null} when absent
     * @param mavenVersion       the Maven the project's wrapper runs, or {@code null} without a wrapper
     * @param httpPort           the port of the default HTTP listener
     * @param httpPortFree       whether that port could be bound when the facts were read
     * @param unopenedPackages   the packages of {@code target/classes} the runtime reaches by reflection and the module
     *                           does not open, with the reason, as {@code vidocq:check-module-info} reads them; {@code
     *                           null} before a compile
     * @param config             the entries of the project's {@code vidocq.properties}, empty without one
     * @param resources          the project's {@code src/main/resources}, whose folders below a resource package an
     *                           extension reads need their own {@code opens} (BUG-20261115-10)
     * @param poms               the {@code pom.xml} and those it inherits from
     * @param sources            the classes of {@code src/main/java}
     * @param legacyNames        the names of Vidocq 0.5 the project holds, each with its new name (Vidocq/vidocq#1477)
     */
    public record Facts(String pom, String moduleInfo, String mavenVersion, int httpPort,
                        boolean httpPortFree, Map<String, String> unopenedPackages, Map<String, String> config,
                        Path resources, PomChain poms, JavaSources sources, Map<String, String> legacyNames) {

        /** The facts of a project that holds no name of Vidocq 0.5: the constructor before Vidocq/vidocq#1477. */
        public Facts(String pom, String moduleInfo, String mavenVersion, int httpPort, boolean httpPortFree,
                     Map<String, String> unopenedPackages, Map<String, String> config, Path resources, PomChain poms,
                     JavaSources sources) {
            this(pom, moduleInfo, mavenVersion, httpPort, httpPortFree, unopenedPackages, config, resources, poms,
                    sources, Map.of());
        }
    }

    /**
     * The facts of the project in {@code projectDir}, {@code portFree} telling whether a port is free; {@code null}
     * when the directory holds no Vidocq project.
     */
    public static Facts read(Path projectDir, IntPredicate portFree) {
        Path pomFile = projectDir.resolve(POM_XML);
        try {
            if (!Files.isRegularFile(pomFile)) {
                return null;
            }
            String pom = Files.readString(pomFile);
            if (!pom.contains("io.vidocq.runtime")) {
                return null;
            }
            Path moduleInfoFile = projectDir.resolve(MODULE_INFO);
            String moduleInfo = Files.isRegularFile(moduleInfoFile) ? Files.readString(moduleInfoFile) : null;
            Path wrapper = wrapperProperties(projectDir);
            String maven = wrapper == null ? null : mavenVersion(Files.readString(wrapper)).orElse(null);
            int port = httpPort(projectDir);
            Map<String, String> unopened = moduleInfo == null ? null
                    : ReflectedPackages.unopened(projectDir.resolve(CLASSES), moduleInfo).orElse(null);
            return new Facts(pom, moduleInfo, maven, port, portFree.test(port), unopened, config(projectDir),
                    projectDir.resolve(RESOURCES), PomChain.read(projectDir, PomChain.localRepository()),
                    JavaSources.read(moduleInfoFile.getParent()), CoordinatesMigration.find(projectDir, pom));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Could not read the project in " + projectDir, e);
        }
    }

    /** The checks of {@code facts} for a project whose dependencies were not resolved, what it declares counting. */
    public static List<Diagnostic> check(Facts facts) {
        return check(facts, DoctorFacts.Extensions.found(0));
    }

    /**
     * The checks of {@code project}, in display order; none for {@code null} facts (no Vidocq project).
     * {@code extensions} is what the resolution of the project's dependencies found.
     */
    public static List<Diagnostic> check(Facts project, DoctorFacts.Extensions extensions) {
        if (project == null) {
            return List.of();
        }
        List<Diagnostic> diagnostics = new ArrayList<>();
        if (!project.legacyNames().isEmpty()) {
            diagnostics.add(CoordinatesMigration.diagnostic(project.legacyNames()));
        }
        // The other checks read the project as the fix leaves it: an extension under its name of 0.5 is declared.
        Facts facts = migrated(project);
        List<RemovedExtensions.Removed> removed = RemovedExtensions.declared(facts.pom());
        if (!removed.isEmpty()) {
            diagnostics.add(RemovedExtensions.diagnostic(removed));
        }
        Map<String, ExtensionCoordinate> declared = catalogExtensions(facts.pom());
        diagnostics.addAll(ApplicationDoctor.check(facts.poms(), extensions));
        if (facts.poms().application()) {
            diagnostics.add(checkConfigImplementation(facts.poms(), extensions));
        }
        diagnostics.add(checkCodegen(facts, declared));
        diagnostics.add(checkIndexer(facts, !declared.isEmpty()));
        diagnostics.add(checkGenerate(facts.poms()));
        diagnostics.add(checkModuleDirectives(facts, declared));
        diagnostics.add(checkDevServices(facts.pom(), declared.keySet(), facts.resources(), facts.config()));
        if (facts.mavenVersion() != null) {
            diagnostics.add(checkMaven(facts.mavenVersion()));
        }
        diagnostics.add(checkPort(facts));
        if (declared.containsKey(JWT)) {
            diagnostics.add(checkJwtVerification(facts.config()));
        }
        checkCrac(declared.keySet(), ModuleLayer.boot().findModule("jdk.crac").isPresent(),
                System.getProperty("os.name", "")).ifPresent(diagnostics::add);
        checkRequiredExtensions(declared.keySet()).ifPresent(diagnostics::add);
        return diagnostics;
    }

    /** {@code facts} with the names of 0.5 of its pom and {@code module-info.java} moved; {@code facts} without any. */
    private static Facts migrated(Facts facts) {
        if (facts.legacyNames().isEmpty()) {
            return facts;
        }
        return new Facts(LegacyCoordinates.rewrite(facts.pom()),
                facts.moduleInfo() == null ? null : LegacyCoordinates.rewrite(facts.moduleInfo()), facts.mavenVersion(),
                facts.httpPort(), facts.httpPortFree(), facts.unopenedPackages(), facts.config(), facts.resources(),
                facts.poms(), facts.sources(), Map.of());
    }

    /**
     * What to tell after {@code vidocq extension add} in {@code projectDir} when the project is not an application
     * yet: the extension alone does not make it start (Vidocq/vidocq#938). The tool adds its own command to fix it.
     */
    public static Optional<String> notAnApplicationYet(Path projectDir) {
        Facts facts = read(projectDir, port -> true);
        List<String> lacking = facts == null ? List.of() : ApplicationDoctor.lacking(facts);
        return lacking.isEmpty() ? Optional.empty() : Optional.of(
                "This project is not a Vidocq application yet and does not start: it lacks "
                        + String.join(", ", lacking) + ".");
    }

    /**
     * The Maven command that fixes the project in {@code projectDir}: {@code mvn vidocq:doctor}, or the full name of the
     * plugin at {@code pluginVersion} while the pom does not declare it, as the prefix does not resolve then.
     */
    public static String fixCommand(Path projectDir, String pluginVersion) {
        Facts facts = read(projectDir, port -> true);
        String goal = facts == null || facts.poms().declaresPlugin() || facts.poms().unread().isPresent()
                ? "vidocq:doctor" : DevServiceWiring.PLUGIN + ":" + pluginVersion + ":doctor";
        return "mvn " + goal + " -Dvidocq.doctor.fix";
    }

    // -------------------------------------------------------------------------
    // Checks
    // -------------------------------------------------------------------------

    /** {@code extensions}, asked once at most: it may run Maven. */
    private static Supplier<DoctorFacts.Extensions> once(Supplier<DoctorFacts.Extensions> extensions) {
        List<DoctorFacts.Extensions> found = new ArrayList<>(1);
        return () -> {
            if (found.isEmpty()) {
                found.add(extensions.get());
            }
            return found.getFirst();
        };
    }

    private static boolean lacksConfigImplementation(Facts facts, Supplier<DoctorFacts.Extensions> resolved) {
        return facts.poms().application() && declaredConfigImplementation(facts.poms()).isEmpty()
                && !resolved.get().configImplementation();
    }

    /** The catalog extension implementing MicroProfile Config the poms declare to run with, a profile's counting. */
    private static Optional<String> declaredConfigImplementation(PomChain poms) {
        return KnownExtensions.catalog().stream()
                .filter(e -> KnownExtensions.isConfigImplementation(e.id()) && poms.declaresAtRunTime(e.coordinate()))
                .map(RegistryEntry::id)
                .findFirst();
    }

    /**
     * The runtime reads its configuration through MicroProfile Config and brings no implementation (#925): an extension
     * the project declares, or one the resolution found, brings it.
     */
    private static Diagnostic checkConfigImplementation(PomChain poms, DoctorFacts.Extensions resolved) {
        Optional<String> named = declaredConfigImplementation(poms);
        if (named.isPresent()) {
            return Diagnostic.ok(CONFIG_CHECK, named.get() + " declared in the dependencies");
        }
        if (resolved.configImplementation()) {
            return Diagnostic.ok(CONFIG_CHECK, "an extension that implements MicroProfile Config is on the class path");
        }
        return Diagnostic.fail(CONFIG_CHECK, "no extension implements MicroProfile Config",
                "The start fails with \"No MicroProfile Config implementation\": Vidocq reads its configuration"
                        + " through MicroProfile Config. Add Ravel with vidocq extension add "
                        + KnownExtensions.DEFAULT_CONFIG_IMPLEMENTATION + ", or the extension of another implementation.")
                .asFixable();
    }

    private static Diagnostic checkCodegen(Facts facts, Map<String, ExtensionCoordinate> extensions) {
        List<ExtensionCoordinate> paths = facts.poms().processorPaths();
        boolean byPlugin = facts.poms().codegenWiredByPlugin();
        List<String> missing = new ArrayList<>();
        extensions.keySet().forEach(id -> KnownExtensions.codegenBundle(id)
                .filter(bundle -> !byPlugin && !paths.contains(bundle))
                .ifPresent(bundle -> missing.add(id + ": " + bundle.artifactId())));
        if (!missing.isEmpty()) {
            return Diagnostic.fail(CODEGEN_CHECK,
                    "missing from annotationProcessorPaths — " + String.join(", ", missing),
                    "Without its bundle an extension's compile-time processing does not run, and vidocq:checkpom"
                            + " fails the build.").asFixable();
        }
        List<String> orphans = orphanCodegens(PomDependencies.processorPaths(facts.pom()), extensions).stream()
                .map(c -> c.artifactId() + " without its extension").toList();
        if (!orphans.isEmpty()) {
            return Diagnostic.warn(CODEGEN_CHECK, String.join(", ", orphans),
                    "A leftover of a removed extension: vidocq:checkpom fails the build on it.").asFixable();
        }
        long wired = extensions.keySet().stream().filter(id -> KnownExtensions.codegenBundle(id).isPresent()).count();
        if (wired == 0) {
            return Diagnostic.ok(CODEGEN_CHECK, "no extension of the project ships one");
        }
        return Diagnostic.ok(CODEGEN_CHECK, byPlugin
                ? wired + " wired by vidocq-runtime-maven-plugin"
                : wired + " wired, one per extension that ships one");
    }

    private static Diagnostic checkIndexer(Facts facts, boolean hasExtensions) {
        if (facts.poms().codegenWiredByPlugin()) {
            return Diagnostic.ok(INDEXER_CHECK, "wired by vidocq-runtime-maven-plugin");
        }
        if (facts.poms().runtimeVersion().isPresent()) {
            if (PomEditor.dropsInheritedProcessorPaths(facts.pom())) {
                return Diagnostic.fail(INDEXER_CHECK,
                        "annotationProcessorPaths replaces the parent's, which hold the indexer",
                        "The application's beans get no generated factory: declare"
                                + " <annotationProcessorPaths combine.children=\"append\">.").asFixable();
            }
            return Diagnostic.ok(INDEXER_CHECK, "wired by vidocq-runtime-parent");
        }
        if (!facts.poms().processorPaths().contains(INDEXER)) {
            // A failure where vidocq:checkpom fails the build: once the project has an extension.
            String detail = INDEXER.artifactId() + " missing from annotationProcessorPaths";
            String hint = "Without vidocq-runtime-parent, the project declares the indexer itself, or its beans get"
                    + " no generated factory.";
            return (hasExtensions ? Diagnostic.fail(INDEXER_CHECK, detail, hint)
                    : Diagnostic.warn(INDEXER_CHECK, detail, hint)).asFixable();
        }
        return Diagnostic.ok(INDEXER_CHECK, INDEXER.artifactId() + " on the processor path");
    }

    /**
     * Whether {@code vidocq:generate} runs on the build, which gives the dependency jars the code the bricks generate
     * for them — repositories, JSON-B bindings, beans — as for the application's own classes.
     */
    private static Diagnostic checkGenerate(PomChain poms) {
        String compact = String.join("", poms.poms()).replaceAll("\\s", "");
        if (compact.contains("<vidocq.generate.skip>true</vidocq.generate.skip>")) {
            return Diagnostic.warn(GENERATE_CHECK, "off (vidocq.generate.skip)",
                    "The dependency jars get no generated code: a repository or a bean a library ships falls back to"
                            + " reflection at run time, or is not found.");
        }
        if (poms.runtimeVersion().filter(ProjectScaffolder::parentRunsGenerate).isPresent()) {
            return Diagnostic.ok(GENERATE_CHECK, "vidocq:generate runs on every build (vidocq-runtime-parent)");
        }
        // Without the parent, the plugin declared as a build extension binds the goal itself (Vidocq/vidocq#380).
        if (poms.runtimeVersion().isEmpty() && poms.codegenWiredByPlugin()) {
            return Diagnostic.ok(GENERATE_CHECK,
                    "vidocq:generate runs on every build (vidocq-runtime-maven-plugin, a build extension)");
        }
        if (compact.contains("<goal>generate</goal>")) {
            return Diagnostic.ok(GENERATE_CHECK, "vidocq:generate declared in the pom");
        }
        return Diagnostic.warn(GENERATE_CHECK, "vidocq:generate does not run",
                "The dependency jars get no generated code. Upgrade vidocq-runtime-parent, declare"
                        + " vidocq-runtime-maven-plugin with <extensions>true</extensions>, or add"
                        + " <goal>generate</goal> to an execution of it.");
    }

    private static Diagnostic checkModuleDirectives(Facts facts, Map<String, ExtensionCoordinate> extensions) {
        if (facts.moduleInfo() == null) {
            return ApplicationDoctor.checkNoModuleInfo(MODULE_CHECK, facts);
        }
        if (ModuleInfoEditor.isOpenModule(facts.moduleInfo())) {
            List<String> opens = ModuleInfoEditor.toOpenModule(facts.moduleInfo()).removed();
            if (!opens.isEmpty()) {
                return Diagnostic.fail(MODULE_CHECK, "an open module declares " + String.join(", ", opens),
                        "An open module opens every package, and javac refuses an opens line inside it.")
                        .asFixable();
            }
        }
        List<String> missing = new ArrayList<>();
        List<String> extensionModules = new ArrayList<>();
        sortMissing(missingDirectives(facts, extensions), missing, extensionModules);
        if (beansLackTheirApi(facts.moduleInfo(), facts.resources().resolveSibling("java"))) {
            missing.add(BeanApi.DIRECTIVE + " (the beans of the application)");
        }
        if (facts.unopenedPackages() != null) {
            facts.unopenedPackages().forEach((pkg, reason) -> missing.add("opens " + pkg + " (" + reason + ")"));
        }
        List<String> problems = new ArrayList<>();
        if (!missing.isEmpty()) {
            // The fix adds the requires of the extensions' modules too: named with the rest.
            missing.addAll(extensionModules);
            problems.add("missing from module-info.java — " + String.join(", ", missing));
        }
        // BUG-20270101-12: the Java module of a removed extension, which javac reports as "module not found".
        List<String> stale = RemovedExtensions.staleRequires(facts.moduleInfo()).stream()
                .map(RemovedExtensions.Stale::describe).toList();
        if (!stale.isEmpty()) {
            problems.add("module-info.java " + String.join(", ", stale));
        }
        if (!problems.isEmpty()) {
            return Diagnostic.fail(MODULE_CHECK, String.join("; ", problems),
                    "The application does not compile, the module path refuses it, or its first request fails:"
                            + " vidocq:check-module-info fails the build on it.").asFixable();
        }
        if (!extensionModules.isEmpty()) {
            return Diagnostic.warn(MODULE_CHECK, "module-info.java does not require the Java module of "
                            + String.join(", ", extensionModules),
                    "Needed only when the application uses the API of that extension, and javac then says so"
                            + " (\"package … is not visible\"): the application starts without it.").asFixable();
        }
        // No count: the pom's extensions are not the extensions of the runtime dependencies the Extensions check counts.
        return Diagnostic.ok(MODULE_CHECK, facts.unopenedPackages() == null
                ? "module-info.java declares what the extensions need; compile to check the packages reached by"
                        + " reflection"
                : "module-info.java declares what the extensions need and opens the packages reached by reflection");
    }

    /**
     * The dev service of each extension that has one, with what it needs to start under {@code vidocq dev},
     * {@code vidocq test} and {@code mvn test} (BUG-20261031-05, -06, -07). A warning: the application still builds,
     * it gets no database, Keycloak or collector without a URL of its own. Not for a dev service the configuration
     * keeps from starting, the pool's on an H2 URL (BUG-20270101-13).
     */
    private static Diagnostic checkDevServices(String pom, Set<String> extensions, Path resources,
                                               Map<String, String> config) {
        List<String> served = served(extensions, resources, config);
        List<String> missing = DevServiceWiring.missing(served, DevServiceWiring.Declared.of(pom));
        if (!missing.isEmpty()) {
            return Diagnostic.warn(DEV_SERVICES_CHECK, String.join("; ", missing),
                    "Without them the application needs a URL of its own (vidocq.pool.url…) to start: vidocq doctor"
                            + " --fix declares them, as vidocq extension add does.").asFixable();
        }
        long withOne = served.stream().filter(id -> DevServiceWiring.provider(id).isPresent()).count();
        List<String> elsewhere = extensions.stream().filter(id -> !served.contains(id)).toList();
        if (!elsewhere.isEmpty()) {
            String none = "none needed for " + String.join(", ", elsewhere) + ", whose configured URL names another"
                    + " database";
            return Diagnostic.ok(DEV_SERVICES_CHECK, withOne == 0 ? none
                    : withOne + " wired for vidocq dev, vidocq test and mvn test; " + none);
        }
        return Diagnostic.ok(DEV_SERVICES_CHECK, withOne == 0 ? "no extension of the project has one"
                : withOne + " wired for vidocq dev, vidocq test and mvn test");
    }

    private static Diagnostic checkMaven(String version) {
        if (olderThan(version, PINNED_MAVEN_VERSION)) {
            return Diagnostic.warn(MAVEN_CHECK,
                    "the wrapper runs Maven " + version + ", Vidocq is built with " + PINNED_MAVEN_VERSION,
                    "Older Mavens print JDK 25 warnings on every build.").asFixable();
        }
        return Diagnostic.ok(MAVEN_CHECK, "Maven " + version + " (wrapper)");
    }

    /**
     * An extension declared without one it requires (Mansart Data without the pool): a warning, shown only then. Not
     * fixable: the application may provide what the missing extension would, its own DataSource for instance.
     */
    private static Optional<Diagnostic> checkRequiredExtensions(Set<String> declared) {
        List<String> missing = new ArrayList<>();
        for (String id : declared) {
            KnownExtensions.requiredExtensions(id).stream()
                    // The Config implementation check reports this one, with its fix and the resolved jars (#925).
                    .filter(required -> !KnownExtensions.CONFIG_SPECIFICATION.equals(required))
                    .filter(required -> declared.stream().noneMatch(d -> KnownExtensions.meets(d, required)))
                    .forEach(required -> missing.add(id + " needs " + required));
        }
        if (missing.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(Diagnostic.warn(REQUIRED_CHECK, String.join(", ", missing),
                "Add it with vidocq extension add, unless the application provides it itself"
                        + " (data-mansart: a @Produces DataSource)."));
    }

    /**
     * The Keycloak dev service sets the verification keys under {@code vidocq dev} and the tests only: without one in
     * the configuration, in any profile, production rejects every token (BUG-20261031-09). Not fixable: only the
     * application knows its identity provider.
     */
    private static Diagnostic checkJwtVerification(Map<String, String> config) {
        boolean set = config.keySet().stream()
                // A %<profile>. prefix counts: %prod.mp.jwt.verify.publickey.location is production's key.
                .map(key -> key.startsWith("%") ? key.substring(key.indexOf('.') + 1) : key)
                .anyMatch(JWT_KEYS::contains);
        if (set) {
            return Diagnostic.ok(JWT_CHECK, "vidocq.properties names the key tokens are verified with");
        }
        return Diagnostic.warn(JWT_CHECK, "no mp.jwt.verify.publickey.location (nor mp.jwt.verify.publickey) in"
                        + " vidocq.properties",
                "The Keycloak dev service sets it under vidocq dev and the tests; in production every token would be"
                        + " rejected. Set it, or set it in the environment, to your identity provider.");
    }

    /**
     * The CRaC check of a project that declares the {@code crac} extension: the JDK that runs this tool must ship
     * {@code jdk.crac} (the extension requires it, so the build and the run need it), and only Linux takes a checkpoint.
     */
    static Optional<Diagnostic> checkCrac(Set<String> extensionIds, boolean jdkHasCrac, String osName) {
        if (!extensionIds.contains(CRAC)) {
            return Optional.empty();
        }
        if (!jdkHasCrac) {
            return Optional.of(Diagnostic.fail(CRAC_CHECK, "this JDK has no jdk.crac module",
                    "The crac extension requires jdk.crac: build and run with a CRaC JDK such as Azul Zulu CRaC 25,"
                            + " in the image too."));
        }
        if (!osName.toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            return Optional.of(Diagnostic.warn(CRAC_CHECK, "jdk.crac is present, but " + osName + " is not Linux",
                    "A checkpoint is taken on Linux only: build and run it in a Linux container."));
        }
        return Optional.of(Diagnostic.ok(CRAC_CHECK, "jdk.crac is present on Linux"));
    }

    private static Diagnostic checkPort(Facts facts) {
        if (facts.httpPortFree()) {
            return Diagnostic.ok(PORT_CHECK, facts.httpPort() + " is free");
        }
        return Diagnostic.warn(PORT_CHECK, facts.httpPort() + " is in use",
                "An application serving HTTP will not start: stop what listens there, unless it is this"
                        + " application, or set " + PORT_KEY + " in vidocq.properties.");
    }

    // -------------------------------------------------------------------------
    // Fix
    // -------------------------------------------------------------------------

    /**
     * Repairs what the checks report as fixable in the project in {@code projectDir}: writes what the application
     * needs to start (the plugin, {@code vidocq.mainModule}, {@code vidocq-runtime-core}, {@code module-info.java}),
     * wires the missing codegen bundles and drops the orphans, makes the processor paths append to the parent's or
     * declares the indexer, declares what the dev services of the extensions need, adds the missing
     * {@code module-info.java} directives and removes a {@code requires} of the Java module of a removed extension,
     * writes a missing Maven wrapper and upgrades an older one. It never removes nor replaces a removed extension.
     * What it adds carries no version when {@code vidocq-runtime-bom} versions it, else the runtime version of the
     * pom's parent, else the one of the Vidocq dependencies there, else {@code defaultRuntimeVersion}.
     *
     * @return whether it changed a file
     */
    public static boolean fix(Path projectDir, String defaultRuntimeVersion, Reporter reporter) throws IOException {
        return fix(projectDir, defaultRuntimeVersion, () -> DoctorFacts.Extensions.found(0), reporter);
    }

    /**
     * {@link #fix(Path, String, Reporter)}, {@code extensions} telling what the dependencies resolve to: the runtime
     * another dependency brings is not added. Asked once at most, as it may run Maven.
     */
    public static boolean fix(Path projectDir, String defaultRuntimeVersion, Supplier<DoctorFacts.Extensions> extensions,
                              Reporter reporter) throws IOException {
        Supplier<DoctorFacts.Extensions> resolved = once(extensions);
        boolean changed = fixWrapper(projectDir, reporter);
        changed |= CoordinatesMigration.fix(projectDir, reporter);
        Facts facts = read(projectDir, port -> true);
        if (facts == null) {
            return changed;
        }
        if (ApplicationDoctor.fix(projectDir, facts, defaultRuntimeVersion, resolved, reporter)) {
            changed = true;
            facts = read(projectDir, port -> true);
        }
        if (facts != null && lacksConfigImplementation(facts, resolved)) {
            ExtensionEditor.Outcome added = ExtensionEditor.edit(projectDir,
                    List.of(KnownExtensions.DEFAULT_CONFIG_IMPLEMENTATION), true, defaultRuntimeVersion, reporter);
            if (added.pomChanged() || added.moduleInfoChanged()) {
                changed = true;
                facts = read(projectDir, port -> true);
            }
        }
        return (facts != null && fixWiring(projectDir, facts, defaultRuntimeVersion, reporter)) || changed;
    }

    /** The repairs of the extensions' wiring: processor paths, dev services, {@code module-info.java} directives. */
    private static boolean fixWiring(Path projectDir, Facts facts, String defaultRuntimeVersion, Reporter reporter)
            throws IOException {
        boolean changed = false;
        Map<String, ExtensionCoordinate> extensions = catalogExtensions(facts.pom());
        String pom = fixPom(facts, extensions, defaultRuntimeVersion, reporter);
        if (!pom.equals(facts.pom())) {
            Files.writeString(projectDir.resolve(POM_XML), pom);
            changed = true;
        }
        if (facts.moduleInfo() != null) {
            changed |= dropOpensOfOpenModule(projectDir, facts.moduleInfo(), reporter);
            changed |= dropStaleRequires(projectDir, reporter);
            List<String> ids = List.copyOf(missingDirectives(facts, extensions).keySet());
            changed |= !ids.isEmpty() && ExtensionEditor.updateModuleInfo(projectDir, ids, true, reporter);
            changed |= readBeanApi(projectDir, reporter);
            changed |= openReflectedPackages(projectDir, facts.unopenedPackages(), reporter);
        }
        return changed;
    }

    /** Adds the {@code requires} the application's beans need (BUG-20261204-74), once the extensions have added theirs. */
    private static boolean readBeanApi(Path projectDir, Reporter reporter) throws IOException {
        Path file = projectDir.resolve(MODULE_INFO);
        String source = Files.readString(file);
        if (!beansLackTheirApi(source, file.getParent())) {
            return false;
        }
        Files.writeString(file, ModuleInfoEditor.add(source, BeanApi.BEANS, List.of(BeanApi.DIRECTIVE)).source());
        reporter.success("module-info.java: " + BeanApi.DIRECTIVE, "read by the application's beans");
        return true;
    }

    private static boolean beansLackTheirApi(String moduleInfo, Path sources) {
        try {
            return BeanApi.missing(moduleInfo, sources);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Could not read the sources in " + sources, e);
        }
    }

    /**
     * Drops the {@code opens} lines of an open module, which javac refuses there; the packages the developer wrote are
     * named, since the open module opens them already.
     */
    private static boolean dropOpensOfOpenModule(Path projectDir, String moduleInfo, Reporter reporter)
            throws IOException {
        if (!ModuleInfoEditor.isOpenModule(moduleInfo)) {
            return false;
        }
        ModuleInfoEditor.OpenModule opened = ModuleInfoEditor.toOpenModule(moduleInfo);
        if (opened.removed().isEmpty()) {
            return false;
        }
        Files.writeString(projectDir.resolve(MODULE_INFO), opened.source());
        opened.handWritten().forEach(pkg -> reporter.warning("module-info.java: removed your `opens " + pkg
                + ";` — the open module opens " + pkg + " already"));
        reporter.success("module-info.java: an open module, " + opened.removed().size() + " opens line(s) removed",
                "javac refuses them in an open module");
        return true;
    }

    /**
     * Takes away each {@code requires} of the Java module of a removed extension (BUG-20270101-12): no artifact
     * provides it, so javac stops on it. Only that line: an {@code opens} it had may serve an extension of the
     * application's own.
     */
    private static boolean dropStaleRequires(Path projectDir, Reporter reporter) throws IOException {
        Path file = projectDir.resolve(MODULE_INFO);
        String source = Files.readString(file);
        List<RemovedExtensions.Stale> stale = RemovedExtensions.staleRequires(source);
        if (stale.isEmpty()) {
            return false;
        }
        String updated = source;
        for (RemovedExtensions.Stale requires : stale) {
            ModuleInfoEditor.Result result = ModuleInfoEditor.removeRequires(updated, requires.module());
            if (result.changed()) {
                updated = result.source();
                reporter.success("module-info.java: removed requires " + requires.module(),
                        requires.removed().id() + " was removed in 1.0.0, no artifact provides its Java module");
            }
        }
        if (updated.equals(source)) {
            return false;
        }
        Files.writeString(file, updated);
        return true;
    }

    /**
     * Opens the packages the runtime reaches by reflection, in the block {@code vidocq:complete-module-info} writes
     * (BUG-20261031-01).
     */
    private static boolean openReflectedPackages(Path projectDir, Map<String, String> unopened, Reporter reporter)
            throws IOException {
        if (unopened == null || unopened.isEmpty()) {
            return false;
        }
        Path file = projectDir.resolve(MODULE_INFO);
        Files.writeString(file, ModuleInfoEditor.openForReflection(Files.readString(file), unopened.keySet()));
        reporter.success("module-info.java opens " + String.join(", ", unopened.keySet()),
                "the runtime reaches them by reflection");
        return true;
    }

    private static String fixPom(Facts facts, Map<String, ExtensionCoordinate> extensions,
                                 String defaultRuntimeVersion, Reporter reporter) {
        String pom = facts.pom();
        PomChain poms = facts.poms();
        String version = ApplicationDoctor.dependencyVersion(poms, defaultRuntimeVersion);
        String fixed = DevServiceWiring.wire(pom, served(extensions.keySet(), facts.resources(), facts.config()), poms,
                defaultRuntimeVersion, reporter).pom();
        List<ExtensionCoordinate> paths = PomDependencies.processorPaths(pom);
        for (ExtensionCoordinate orphan : orphanCodegens(paths, extensions)) {
            fixed = PomEditor.removeAnnotationProcessorPath(fixed, orphan).pom();
            reporter.success("Unwired " + orphan.artifactId(), "its extension is not a dependency");
        }
        if (poms.codegenWiredByPlugin()) {
            // The plugin adds the indexer and the bundles to the processor path itself.
            return fixed;
        }
        for (String id : extensions.keySet()) {
            Optional<ExtensionCoordinate> bundle = KnownExtensions.codegenBundle(id)
                    .filter(b -> !poms.processorPaths().contains(b));
            if (bundle.isPresent()) {
                fixed = PomEditor.addAnnotationProcessorPath(fixed, bundle.get(), version,
                        poms.compilerPluginVersion()).pom();
                reporter.success("Wired " + bundle.get().artifactId(), "annotationProcessorPaths");
            }
        }
        if (poms.runtimeVersion().isPresent()) {
            PomEditor.Result appended = PomEditor.appendToInheritedProcessorPaths(fixed);
            if (appended.changed()) {
                fixed = appended.pom();
                reporter.success("annotationProcessorPaths now appends to the parent's",
                        "keeps the Vauban indexer, " + INDEXER.artifactId());
            }
        } else if (!poms.processorPaths().contains(INDEXER)) {
            fixed = PomEditor.addAnnotationProcessorPath(fixed, INDEXER, version, poms.compilerPluginVersion()).pom();
            reporter.success("Wired " + INDEXER.artifactId(), "the Vauban indexer");
        }
        return fixed;
    }

    private static boolean fixWrapper(Path projectDir, Reporter reporter) throws IOException {
        if (!Files.isRegularFile(projectDir.resolve(POM_XML))) {
            return false;
        }
        Path wrapper = wrapperProperties(projectDir);
        if (wrapper == null || !Files.isRegularFile(wrapper.getParent().getParent().getParent().resolve("mvnw"))) {
            ProjectScaffolder.writeMavenWrapper(projectDir);
            reporter.success("Wrote the Maven wrapper", "mvnw, mvnw.cmd, " + WRAPPER_PROPERTIES);
            return true;
        }
        String properties = Files.readString(wrapper);
        Optional<String> version = mavenVersion(properties);
        if (version.isPresent() && olderThan(version.get(), PINNED_MAVEN_VERSION)) {
            Files.writeString(wrapper, properties.replace("apache-maven-" + version.get() + "-bin.zip",
                    "apache-maven-" + PINNED_MAVEN_VERSION + "-bin.zip")
                    .replace("/apache-maven/" + version.get() + "/", "/apache-maven/" + PINNED_MAVEN_VERSION + "/"));
            Path shown = wrapper.startsWith(projectDir.toAbsolutePath())
                    ? projectDir.toAbsolutePath().relativize(wrapper) : wrapper;
            reporter.success("Maven " + version.get() + " → " + PINNED_MAVEN_VERSION, shown.toString());
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Reading
    // -------------------------------------------------------------------------

    /** The catalog extensions the pom declares, by catalog id, in the pom's order. */
    private static Map<String, ExtensionCoordinate> catalogExtensions(String pom) {
        Map<String, ExtensionCoordinate> extensions = new LinkedHashMap<>();
        for (ExtensionCoordinate dependency : PomDependencies.parse(pom)) {
            KnownExtensions.catalog().stream()
                    .filter(e -> e.coordinate().equals(dependency))
                    .findFirst()
                    .ifPresent(e -> extensions.put(e.id(), dependency));
        }
        return extensions;
    }

    /** The catalog codegen bundles on the processor path whose extension the pom does not declare, nor another brings. */
    private static List<ExtensionCoordinate> orphanCodegens(List<ExtensionCoordinate> paths,
                                                           Map<String, ExtensionCoordinate> extensions) {
        Set<String> brought = KnownExtensions.brought(extensions.keySet());
        return KnownExtensions.catalog().stream()
                .filter(e -> !extensions.containsKey(e.id()) && !brought.contains(e.id()))
                .flatMap(e -> KnownExtensions.codegenBundle(e.id()).stream())
                .filter(paths::contains)
                .toList();
    }

    /**
     * Sorts the directives {@code byId} lacks into {@code missing}, which the build checks, and {@code
     * extensionModules}, the {@code requires} of the extensions' own Java modules, which it does not
     * ({@link #requiresItsModule}); each as {@code <id>: <directive>}.
     */
    private static void sortMissing(Map<String, List<String>> byId, List<String> missing,
                                    List<String> extensionModules) {
        byId.forEach((id, directives) -> {
            for (String d : directives) {
                (requiresItsModule(id, d) ? extensionModules : missing).add(id + ": " + d);
            }
        });
    }

    /**
     * Whether {@code directive} is the {@code requires} of the Java module of extension {@code id}. javac asks for it
     * when the application uses the extension's API, {@code vidocq:check-module-info} never does, and the application
     * starts without it: every module of the module path is resolved (BUG-20270101-58).
     */
    private static boolean requiresItsModule(String id, String directive) {
        return KnownExtensions.moduleName(id).map(module -> directive.equals("requires " + module)).orElse(false);
    }

    /** The directives each extension needs that {@code module-info.java} lacks, by extension id. */
    private static Map<String, List<String>> missingDirectives(Facts facts,
                                                               Map<String, ExtensionCoordinate> extensions) {
        Map<String, List<String>> missing = new LinkedHashMap<>();
        for (String id : extensions.keySet()) {
            List<String> lacking = ModuleInfoEditor.missing(facts.moduleInfo(),
                    KnownExtensions.moduleDirectives(id, facts.resources()));
            if (!lacking.isEmpty()) {
                missing.put(id, lacking);
            }
        }
        return missing;
    }

    /** The {@code maven-wrapper.properties} of {@code start} or of a parent holding {@code mvnw}, else null. */
    private static Path wrapperProperties(Path start) {
        for (Path dir : MavenWrapper.roots(start)) {
            Path properties = dir.resolve(WRAPPER_PROPERTIES);
            if (Files.isRegularFile(properties)) {
                return properties;
            }
        }
        return null;
    }

    /** The Maven version a {@code maven-wrapper.properties} downloads. */
    static Optional<String> mavenVersion(String wrapperProperties) {
        Matcher m = MAVEN_DISTRIBUTION.matcher(wrapperProperties);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    /**
     * Whether Maven {@code version} is older than {@code reference}, comparing the numbers of
     * {@code major.minor.patch}; a qualifier such as {@code -rc-4} is ignored.
     */
    static boolean olderThan(String version, String reference) {
        int[] a = numbers(version);
        int[] b = numbers(reference);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return a[i] < b[i];
            }
        }
        return false;
    }

    private static int[] numbers(String version) {
        String[] parts = version.split("-", 2)[0].split("\\.", -1);
        int[] numbers = new int[3];
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                numbers[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException _) {
                numbers[i] = 0;
            }
        }
        return numbers;
    }

    /**
     * {@code ids} without those whose dev service would not start: read from every file the dev service reads, of
     * the project whose {@code src/main/resources} is {@code resources}, or from {@code config} alone when the facts
     * name no folder (BUG-20270101-13).
     */
    private static List<String> served(Collection<String> ids, Path resources, Map<String, String> config) {
        return resources == null ? DevServiceWiring.served(ids, config)
                : DevServiceWiring.served(ids, resources.getParent().getParent().getParent());
    }

    /** The entries of the project's configuration file; empty without one. */
    private static Map<String, String> config(Path projectDir) throws IOException {
        Optional<Path> file = ConfigFile.locate(projectDir, Files::isRegularFile);
        return file.isEmpty() ? Map.of() : PropertiesText.entries(ConfigFileText.read(file.get()));
    }

    /**
     * The port of the default listener: {@value #LISTENER_PORT_KEY}, which wins, else its alias
     * {@value #PORT_KEY}, else {@value #DEFAULT_HTTP_PORT}.
     */
    private static int httpPort(Path projectDir) throws IOException {
        Optional<Path> config = ConfigFile.locate(projectDir, Files::isRegularFile);
        if (config.isEmpty()) {
            return DEFAULT_HTTP_PORT;
        }
        Map<String, String> entries = PropertiesText.entries(ConfigFileText.read(config.get()));
        String value = entries.getOrDefault(LISTENER_PORT_KEY, entries.get(PORT_KEY));
        try {
            return value == null ? DEFAULT_HTTP_PORT : Integer.parseInt(value.strip());
        } catch (NumberFormatException _) {
            return DEFAULT_HTTP_PORT;
        }
    }
}

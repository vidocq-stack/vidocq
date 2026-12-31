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
package io.vidocq.jakartaee.mansart.data.processor;

import javax.annotation.processing.Filer;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Writes, for each package with entities or repositories, a {@code _MansartComponents} class implementing
 * {@code io.vidocq.jakartaee.mansart.data.core.GeneratedComponents} (MANSART-038), and the {@code META-INF/services} file that
 * declares them. The class hands Mansart the entity models and creates the repository implementations by plain calls
 * compiled in the application's module: Mansart reaches them without reflection, so a named module needs no
 * {@code opens} or {@code exports} for them.
 *
 * <p>A class is written at the end of each round for what the round produced; a package that gets more in a later
 * round gets a second class ({@code _MansartComponents2}, …). The services file is a resource, written at the end.</p>
 *
 * <p>A compilation of test sources over a main output that holds a package's {@code _MansartComponents} names that
 * package's classes {@code _MansartComponentsTests}, {@code _MansartComponentsTests2}, … (BUG-20261222-30): a class of
 * the main name would hide the main one when the tests run, and Eclipse refuses it as already defined. Both are
 * listed in their output's services file, so the tests find the main components and their own.</p>
 */
final class ComponentsWriter {

    static final String SERVICE = "io.vidocq.jakartaee.mansart.data.core.GeneratedComponents";
    private static final String NAME = "_MansartComponents";
    private static final String END_METHOD = "    }";

    private final SourceSink sink;
    private final Predicate<String> mainHolds;
    private final Map<String, String> names = new HashMap<>();
    private final Map<String, List<String[]>> entities = new LinkedHashMap<>();
    private final Map<String, List<String[]>> repositories = new LinkedHashMap<>();
    private final Map<String, Integer> written = new HashMap<>();
    private final List<String> providers = new ArrayList<>();

    /** An entity line of a generated class: the entity, then its metamodel. */
    private static final Pattern ENTITY = Pattern.compile(
            "if \\(entity == ([\\w.$]+)\\.class\\) return .* ([\\w.$]+)\\.\\$MODEL;");
    /** A repository line of a generated class: the repository, then its implementation. */
    private static final Pattern REPOSITORY = Pattern.compile(
            "if \\(repository == ([\\w.$]+)\\.class\\) return new ([\\w.$]+)\\(runtime\\);");
    /**
     * What the previous build's classes held, by package, and the classes it read them from. An IDE compiles the
     * changed sources only, over the output of its previous build (BUG-20261222-58): a package's class written again
     * keeps the entities and repositories of the sources it did not compile. Maven deletes the generated sources and
     * the services file before a compilation, so a full build reads nothing.
     */
    private final Map<String, List<String[]>> previousEntities = new HashMap<>();
    private final Map<String, List<String[]>> previousRepositories = new HashMap<>();
    private final Map<String, List<String>> previousClasses = new HashMap<>();
    private final List<String> previousProviders = new ArrayList<>();
    /** The previous classes whose entries a class of this compilation took over. */
    private final Set<String> superseded = new HashSet<>();
    private Predicate<String> exists = _ -> false;
    private Predicate<String> stillHolds = _ -> false;

    /** {@code mainHolds} tells whether a qualified class name belongs to the main compilation of a test one. */
    ComponentsWriter(SourceSink sink, Predicate<String> mainHolds) {
        this.sink = sink;
        this.mainHolds = mainHolds;
    }

    /** An entity of {@code pkg}, referenced as {@code entity}, whose model is {@code metamodel.$MODEL}. */
    void entity(String pkg, String entity, String metamodel) {
        entities.computeIfAbsent(pkg, _ -> new ArrayList<>()).add(new String[] {entity, metamodel});
    }

    /** A repository of {@code pkg}, referenced as {@code repository}, implemented by {@code implementation}. */
    void repository(String pkg, String repository, String implementation) {
        repositories.computeIfAbsent(pkg, _ -> new ArrayList<>()).add(new String[] {repository, implementation});
    }

    /** Writes the classes of what this round produced. */
    void endOfRound() throws IOException {
        List<String> packages = new ArrayList<>(entities.keySet());
        for (String pkg : repositories.keySet()) {
            if (!packages.contains(pkg)) {
                packages.add(pkg);
            }
        }
        for (String pkg : packages) {
            write(pkg, entities.getOrDefault(pkg, List.of()), repositories.getOrDefault(pkg, List.of()));
        }
        entities.clear();
        repositories.clear();
    }

    /**
     * Reads what the previous build wrote, before this compilation writes anything. {@code exists} tells whether a
     * class is there; {@code stillHolds}, whether an entity or a repository is there and was not compiled again (then
     * this compilation decides on it).
     */
    void readPrevious(Filer filer, Predicate<String> exists, Predicate<String> stillHolds) {
        this.exists = exists;
        this.stillHolds = stillHolds;
        String services = "META-INF/services/" + SERVICE;
        for (String provider : Previous.lines(filer, StandardLocation.CLASS_OUTPUT, "", services)) {
            previousProviders.add(provider);
            int dot = provider.lastIndexOf('.');
            String pkg = dot < 0 ? "" : provider.substring(0, dot);
            String simple = provider.substring(dot + 1);
            String source = simple.startsWith(NAME)
                    ? Previous.text(filer, StandardLocation.SOURCE_OUTPUT, pkg, simple + ".java") : "";
            if (!source.isEmpty()) {
                collect(ENTITY, source, previousEntities.computeIfAbsent(pkg, _ -> new ArrayList<>()));
                collect(REPOSITORY, source, previousRepositories.computeIfAbsent(pkg, _ -> new ArrayList<>()));
                previousClasses.computeIfAbsent(pkg, _ -> new ArrayList<>()).add(provider);
            }
        }
    }

    private static void collect(Pattern pattern, String source, List<String[]> into) {
        Matcher m = pattern.matcher(source);
        while (m.find()) {
            into.add(new String[] {m.group(1), m.group(2)});
        }
    }

    /** {@code current}, then the previous entries of the same package that still hold and are not in it. */
    private List<String[]> withPrevious(List<String[]> current, List<String[]> previous) {
        List<String[]> all = new ArrayList<>(current);
        Set<String> known = new HashSet<>();
        current.forEach(e -> known.add(e[0]));
        for (String[] e : previous == null ? List.<String[]>of() : previous) {
            if (known.add(e[0]) && stillHolds.test(e[0]) && exists.test(e[1])) {
                all.add(e);
            }
        }
        return all;
    }

    /** Writes {@code META-INF/services/…GeneratedComponents}, when a class was written or listed before. */
    void writeServices(Filer filer) throws IOException {
        Set<String> listed = new LinkedHashSet<>(providers);
        for (String previous : previousProviders) {
            if (!superseded.contains(previous) && exists.test(previous)) {
                listed.add(previous);
            }
        }
        if (listed.isEmpty() && previousProviders.isEmpty()) {
            return;
        }
        var file = filer.createResource(StandardLocation.CLASS_OUTPUT, "", "META-INF/services/" + SERVICE);
        try (Writer w = file.openWriter()) {
            for (String provider : listed) {
                w.write(provider);
                w.write('\n');
            }
        }
    }

    private void write(String pkg, List<String[]> roundEntities, List<String[]> roundRepositories) throws IOException {
        int n = written.merge(pkg, 1, Integer::sum);
        List<String[]> pkgEntities = roundEntities;
        List<String[]> pkgRepositories = roundRepositories;
        if (n == 1 && previousClasses.containsKey(pkg)) {
            pkgEntities = withPrevious(roundEntities, previousEntities.get(pkg));
            pkgRepositories = withPrevious(roundRepositories, previousRepositories.get(pkg));
            superseded.addAll(previousClasses.get(pkg));
        }
        String name = names.computeIfAbsent(pkg, p -> mainHolds.test(qualified(p, NAME)) ? NAME + "Tests" : NAME);
        String simple = n == 1 ? name : name + n;
        String fqn = qualified(pkg, simple);
        try (PrintWriter w = new PrintWriter(sink.createSource(fqn))) {
            if (!pkg.isEmpty()) {
                w.println("package " + pkg + ";");
                w.println();
            }
            w.println(GeneratedMarker.LINE);
            w.println("public final class " + simple + " implements " + SERVICE + " {");
            w.println();
            w.println("    public " + simple + "() {");
            w.println(END_METHOD);
            w.println();
            w.println("    @Override");
            w.println("    @SuppressWarnings(\"unchecked\")");
            w.println("    public <T> io.vidocq.jakartaee.mansart.data.dialect.EntityModel<T> model(Class<T> entity) {");
            for (String[] e : pkgEntities) {
                w.println("        if (entity == " + e[0] + ".class) return (io.vidocq.jakartaee.mansart.data.dialect.EntityModel<T>) "
                        + "(io.vidocq.jakartaee.mansart.data.dialect.EntityModel<?>) " + e[1] + ".$MODEL;");
            }
            w.println("        return null;");
            w.println(END_METHOD);
            w.println();
            w.println("    @Override");
            w.println("    public Object repository(Class<?> repository, io.vidocq.jakartaee.mansart.data.core.RepositoryRuntime runtime) {");
            for (String[] r : pkgRepositories) {
                w.println("        if (repository == " + r[0] + ".class) return new " + r[1] + "(runtime);");
            }
            w.println("        return null;");
            w.println(END_METHOD);
            w.println("}");
        }
        providers.add(fqn);
    }

    private static String qualified(String pkg, String simple) {
        return pkg.isEmpty() ? simple : pkg + "." + simple;
    }
}

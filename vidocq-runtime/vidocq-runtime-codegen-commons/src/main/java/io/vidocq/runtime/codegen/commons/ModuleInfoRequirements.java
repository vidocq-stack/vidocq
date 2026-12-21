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
package io.vidocq.runtime.codegen.commons;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.ModuleElement.OpensDirective;
import javax.lang.model.element.ModuleElement.RequiresDirective;
import javax.tools.Diagnostic;
import java.lang.module.ModuleDescriptor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Verifies, at annotation-processing time, that the {@code module-info.java} of the module under
 * compilation declares the module directives a Vidocq extension needs at runtime — the {@code requires}
 * and {@code opens} that compile fine on the classpath/TCK but break only on the module path (a real
 * {@code docker compose up} / jlink boot).
 *
 * <p>A processor that generates code into the consumer module (or scans its packages) knows exactly
 * what the runtime will need; it expresses that as a set of {@link Requirement}s and calls
 * {@link #verify}, which emits a {@link Diagnostic.Kind#ERROR} per missing directive, failing the
 * compile with a copy-pasteable fix.</p>
 *
 * <p>An <em>unnamed</em> consumer module (a classpath build, e.g. some tests/TCK runs) is skipped:
 * there is no module encapsulation to satisfy, so the directives are neither present nor needed.</p>
 */
public final class ModuleInfoRequirements {

    private ModuleInfoRequirements() {
    }

    /**
     * Returns the subset of {@code required} directives the consumer module does NOT satisfy. Pure —
     * reads {@link ModuleElement#getDirectives()} only, never touches the {@code Messager}. Returns an
     * empty list when {@code consumer} is {@code null} or unnamed (classpath build — nothing to check).
     */
    public static List<Requirement> missing(ModuleElement consumer, Collection<Requirement> required) {
        if (consumer == null || consumer.isUnnamed()) {
            return List.of();
        }
        Set<String> requiresDeclared = new HashSet<>();
        // the subset declared `requires static`: compile-time only, so weaker at run time.
        Set<String> requiresStaticDeclared = new HashSet<>();
        // package -> declared target modules; an empty set means an UNQUALIFIED `opens <pkg>;`.
        Map<String, Set<String>> opensDeclared = new HashMap<>();
        for (ModuleElement.Directive directive : consumer.getDirectives()) {
            switch (directive.getKind()) {
                case REQUIRES -> {
                    RequiresDirective requires = (RequiresDirective) directive;
                    String module = requires.getDependency().getQualifiedName().toString();
                    requiresDeclared.add(module);
                    if (requires.isStatic()) {
                        requiresStaticDeclared.add(module);
                    }
                }
                case OPENS -> recordOpens((OpensDirective) directive, opensDeclared);
                default -> {
                    // exports / uses / provides are not part of the requirement model.
                }
            }
        }
        boolean openModule = consumer.isOpen();
        List<Requirement> unmet = new ArrayList<>();
        for (Requirement r : required) {
            // An `open module` opens every package unqualified, satisfying any opens requirement.
            if (r.kind() == Requirement.Kind.OPENS && openModule) {
                continue;
            }
            if (!isSatisfied(r, requiresDeclared, requiresStaticDeclared, opensDeclared)) {
                unmet.add(r);
            }
        }
        return unmet;
    }

    /** Records {@code opens} in {@code opensDeclared}: package -> target modules, empty when unqualified. */
    private static void recordOpens(OpensDirective opens, Map<String, Set<String>> opensDeclared) {
        String pkg = opens.getPackage().getQualifiedName().toString();
        Set<String> targets = opens.getTargetModules() == null
                ? Set.of()
                : opens.getTargetModules().stream()
                        .map(m -> m.getQualifiedName().toString())
                        .collect(Collectors.toSet());
        opensDeclared.merge(pkg, new HashSet<>(targets), (a, b) -> {
            // Two opens of the same package: an unqualified one (empty) always wins.
            if (a.isEmpty() || b.isEmpty()) {
                return Set.of();
            }
            a.addAll(b);
            return a;
        });
    }

    /**
     * Returns the subset of {@code required} directives a compiled {@link ModuleDescriptor} does NOT
     * satisfy. Used by build tooling (the Maven check goal) that reads {@code module-info.class}
     * rather than a {@code ModuleElement}. An {@code open} module satisfies every {@code opens}.
     */
    public static List<Requirement> missing(ModuleDescriptor descriptor, Collection<Requirement> required) {
        return missing(descriptor, required, name -> Optional.empty());
    }

    /**
     * {@link #missing(ModuleDescriptor, Collection)}, where a {@code requires} also counts when a module the
     * descriptor requires re-exports it with {@code requires transitive}: an extension that brings its API modules
     * that way spares the application a line per module (Vidocq/vidocq#1241). The re-exports of a plain
     * {@code requires} are followed through chains of {@code requires transitive}; those of a {@code requires static}
     * only satisfy a {@code requires static} requirement, since that module is absent at run time. An {@code opens}
     * is never inherited.
     *
     * @param moduleFinder the descriptor of a module by name, empty when unknown (such a module re-exports nothing)
     */
    public static List<Requirement> missing(ModuleDescriptor descriptor, Collection<Requirement> required,
                                            Function<String, Optional<ModuleDescriptor>> moduleFinder) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(moduleFinder, "moduleFinder");
        Set<String> plain = new HashSet<>();
        Set<String> requiresStaticDeclared = new HashSet<>();
        for (ModuleDescriptor.Requires r : descriptor.requires()) {
            if (r.modifiers().contains(ModuleDescriptor.Requires.Modifier.STATIC)) {
                requiresStaticDeclared.add(r.name());
            } else {
                plain.add(r.name());
            }
        }
        Set<String> requiresDeclared = new HashSet<>(plain);
        requiresDeclared.addAll(requiresStaticDeclared);
        // What the declared modules re-export: the strong set is read at run time too, the weak one at compile time only.
        Set<String> reExportedByPlain = reExported(plain, moduleFinder);
        Set<String> reExportedByStatic = reExported(requiresStaticDeclared, moduleFinder);
        requiresDeclared.addAll(reExportedByPlain);
        requiresDeclared.addAll(reExportedByStatic);
        requiresStaticDeclared.addAll(reExportedByStatic);
        requiresStaticDeclared.removeAll(reExportedByPlain);
        Map<String, Set<String>> opensDeclared = new HashMap<>();
        for (ModuleDescriptor.Opens o : descriptor.opens()) {
            opensDeclared.put(o.source(), o.isQualified() ? new HashSet<>(o.targets()) : Set.of());
        }
        boolean openModule = descriptor.isOpen();
        List<Requirement> unmet = new ArrayList<>();
        for (Requirement r : required) {
            // An `open module` opens every package unqualified, satisfying any opens requirement.
            if (r.kind() == Requirement.Kind.OPENS && openModule) {
                continue;
            }
            if (!isSatisfied(r, requiresDeclared, requiresStaticDeclared, opensDeclared)) {
                unmet.add(r);
            }
        }
        return unmet;
    }

    /** The modules {@code roots} re-export, following {@code requires transitive} only; a cycle stops the walk. */
    private static Set<String> reExported(Set<String> roots, Function<String, Optional<ModuleDescriptor>> finder) {
        Set<String> found = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(roots);
        Set<String> visited = new HashSet<>(roots);
        while (!pending.isEmpty()) {
            finder.apply(pending.pop()).ifPresent(module -> {
                for (ModuleDescriptor.Requires r : module.requires()) {
                    if (r.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)) {
                        found.add(r.name());
                        if (visited.add(r.name())) {
                            pending.push(r.name());
                        }
                    }
                }
            });
        }
        return found;
    }

    private static boolean isSatisfied(Requirement r, Set<String> requiresDeclared,
                                       Set<String> requiresStaticDeclared,
                                       Map<String, Set<String>> opensDeclared) {
        return switch (r.kind()) {
            // A `requires static` declaration does NOT satisfy a plain requirement: the module is
            // absent at run time (BUG-20261107-03). The reverse does, being stronger.
            case REQUIRES -> requiresDeclared.contains(r.name())
                    && !requiresStaticDeclared.contains(r.name());
            case REQUIRES_STATIC -> requiresDeclared.contains(r.name());
            case OPENS -> {
                if (!opensDeclared.containsKey(r.name())) {
                    yield false;
                }
                Set<String> declaredTargets = opensDeclared.get(r.name());
                if (r.to().isEmpty()) {
                    // Need an unqualified opens: a qualified declaration does NOT satisfy it.
                    yield declaredTargets.isEmpty();
                }
                // Need a qualified opens to specific modules: an unqualified declaration is broader and
                // covers it; otherwise every required target must be present.
                yield declaredTargets.isEmpty() || declaredTargets.containsAll(r.to());
            }
        };
    }

    /**
     * Verifies the directives of {@code consumer}, emitting an {@link Diagnostic.Kind#ERROR} for each
     * missing one (which fails the compilation). No-op when {@code consumer} is null/unnamed.
     */
    public static void verify(ProcessingEnvironment env, ModuleElement consumer,
                              Collection<Requirement> required) {
        for (Requirement r : missing(consumer, required)) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, format(consumer, r));
        }
    }

    /**
     * Convenience overload: resolves the consumer module from {@code anchor} (any element being
     * processed) via {@link javax.lang.model.util.Elements#getModuleOf(Element)} and verifies it.
     */
    public static void verify(ProcessingEnvironment env, Element anchor, Collection<Requirement> required) {
        ModuleElement consumer = anchor == null ? null : env.getElementUtils().getModuleOf(anchor);
        verify(env, consumer, required);
    }

    private static String format(ModuleElement consumer, Requirement r) {
        StringBuilder sb = new StringBuilder()
                .append("module-info of '").append(consumer.getQualifiedName())
                .append("' is missing a directive required by a Vidocq extension: add  ")
                .append(r.directive());
        if (!r.reason().isBlank()) {
            sb.append("  (").append(r.reason()).append(')');
        }
        return sb.toString();
    }
}

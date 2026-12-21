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
package io.vidocq.runtime.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleReader;
import java.lang.module.ResolvedModule;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The providers a named module's {@code META-INF/services} files list for its own classes and its descriptor does not
 * declare. A named module is asked for its providers through its descriptor only: those, the classes the annotation
 * processors generate ({@code _VaubanComponents}, Cassini's routes, ...), are not found, and each brick falls back to
 * reflection, which needs the application to open its packages (BUG-20261221-52). The application layer the runtime
 * builds declares them itself; a test or an IDE launch on the module path does not, unless the build did
 * ({@code vidocq:module-provides}).
 */
final class UndeclaredProviders {

    private static final String SERVICES = "META-INF/services/";

    /** What to do about it, for the startup anomaly. */
    static final String HINT = "Build the module with Maven, whose vidocq:module-provides (bound by"
            + " vidocq-runtime-parent at process-classes) declares them in the compiled module-info.class; in Eclipse or"
            + " VS Code, update the Maven project so that m2e runs that goal after each build. Until then, the bricks"
            + " reach the classes by reflection, which needs the packages opened.";

    private UndeclaredProviders() {}

    /**
     * Service binary name to the providers of {@code module} its services files list and its descriptor does not
     * {@code provides}, in file order; empty for a {@code null} or unnamed module, or one whose files cannot be read.
     */
    static Map<String, List<String>> of(Module module) {
        Optional<ResolvedModule> resolved = resolved(module);
        if (resolved.isEmpty()) {
            return Map.of();
        }
        ModuleDescriptor descriptor = module.getDescriptor();
        Map<String, Set<String>> declared = descriptor.provides().stream().collect(Collectors.toMap(
                ModuleDescriptor.Provides::service, p -> Set.copyOf(p.providers())));
        Set<String> packages = module.getPackages();
        Map<String, List<String>> missing = new TreeMap<>();
        try (ModuleReader reader = resolved.get().reference().open()) {
            for (String file : reader.list().filter(UndeclaredProviders::isServicesFile).sorted().toList()) {
                String service = file.substring(SERVICES.length());
                List<String> undeclared = new ArrayList<>();
                for (String provider : providers(reader, file)) {
                    if (packages.contains(packageOf(provider))
                            && !declared.getOrDefault(service, Set.of()).contains(provider)) {
                        undeclared.add(provider);
                    }
                }
                if (!undeclared.isEmpty()) {
                    missing.put(service, List.copyOf(undeclared));
                }
            }
        } catch (IOException | UncheckedIOException _) {
            return Map.of();
        }
        return missing;
    }

    /** The startup anomaly: the module and one {@code provides} directive per service it lacks. */
    static String message(String module, Map<String, List<String>> missing) {
        String directives = new TreeMap<>(missing).entrySet().stream()
                .map(e -> "provides " + e.getKey() + " with " + String.join(", ", e.getValue()))
                .collect(Collectors.joining("; "));
        return "The application module " + module + " lists in META-INF/services generated providers its"
                + " module-info.class does not declare (" + directives + "): on the module path, as in a test or an"
                + " IDE launch, they are not found.";
    }

    private static Optional<ResolvedModule> resolved(Module module) {
        if (module == null || !module.isNamed() || module.getLayer() == null) {
            return Optional.empty();
        }
        return module.getLayer().configuration().findModule(module.getName());
    }

    private static boolean isServicesFile(String name) {
        return name.startsWith(SERVICES) && name.indexOf('/', SERVICES.length()) < 0 && name.length() > SERVICES.length();
    }

    private static Set<String> providers(ModuleReader reader, String file) throws IOException {
        Set<String> providers = new LinkedHashSet<>();
        Optional<InputStream> in = reader.open(file);
        if (in.isEmpty()) {
            return providers;
        }
        String text;
        try (InputStream stream = in.get()) {
            text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String line : text.split("\\R")) {
            int hash = line.indexOf('#');
            String provider = (hash < 0 ? line : line.substring(0, hash)).strip();
            if (!provider.isEmpty()) {
                providers.add(provider);
            }
        }
        return providers;
    }

    private static String packageOf(String binaryName) {
        int dot = binaryName.lastIndexOf('.');
        return dot < 0 ? "" : binaryName.substring(0, dot);
    }
}

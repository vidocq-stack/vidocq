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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The {@code requires} of a module that holds a bean: what Vauban generates for the bean reads {@code
 * io.vidocq.vauban.api}, which brings the CDI and Inject APIs the bean is written with. Most extensions re-export it, and
 * an application without one of them had no module to read it from (BUG-20261204-74).
 */
final class BeanApi {

    static final String DIRECTIVE = "requires io.vidocq.vauban.api";

    /** The id that marks the line {@code vidocq doctor --fix} writes, as {@link ModuleInfoEditor#REFLECTION}. */
    static final String BEANS = "beans";

    /** The extensions whose directives give the API already ({@code BeanApiTest} reads them from the modules). */
    static final Set<String> GIVEN_BY = Set.of("concurrency-huygens", "data-mansart", "health-knock", "metrics-dirac",
            "migration", "persistence-noether", "pool-mansart", "rest-cassini", "security-kerckhoffs", "servlet-foy",
            "transactions-mansart", "webserver-chappe");

    /** The modules an extension that does not give the API makes the application read. */
    private static final Set<String> WITHOUT_IT = KnownExtensions.catalog().stream().map(RegistryEntry::id)
            .filter(id -> !GIVEN_BY.contains(id))
            .flatMap(id -> Stream.concat(KnownExtensions.moduleName(id).stream(),
                    KnownExtensions.moduleRequires(id).stream()))
            .collect(Collectors.toSet());

    private static final Pattern COMMENTS = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);
    private static final Pattern REQUIRES = Pattern.compile("\\brequires\\s+(?:(?:transitive|static)\\s+)*([\\w.]+)");
    private static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+jakarta\\.(?:enterprise|inject)\\.",
            Pattern.MULTILINE);

    private BeanApi() {}

    /**
     * Whether the module surely does not read the API: it requires only modules known not to give it. Any other module,
     * a library's for instance, may re-export it.
     */
    static boolean unread(String moduleInfo) {
        Matcher required = REQUIRES.matcher(COMMENTS.matcher(moduleInfo).replaceAll(" "));
        return required.results().map(r -> r.group(1)).allMatch(BeanApi::doesNotGiveIt);
    }

    private static boolean doesNotGiveIt(String module) {
        return module.startsWith("java.") || module.startsWith("jdk.") || module.startsWith("jakarta.")
                || WITHOUT_IT.contains(module);
    }

    /** Whether {@code moduleInfo} lacks {@link #DIRECTIVE}: a class of {@code sources} uses CDI, and it does not read it. */
    static boolean missing(String moduleInfo, Path sources) throws IOException {
        if (!unread(moduleInfo) || !Files.isDirectory(sources)) {
            return false;
        }
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                // An import is ASCII, whatever the encoding of the source.
                if (IMPORT.matcher(Files.readString(file, StandardCharsets.ISO_8859_1)).find()) {
                    return true;
                }
            }
        }
        return false;
    }
}

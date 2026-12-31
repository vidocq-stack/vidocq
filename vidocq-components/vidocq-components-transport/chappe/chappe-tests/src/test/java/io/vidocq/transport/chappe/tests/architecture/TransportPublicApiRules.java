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
package io.vidocq.transport.chappe.tests.architecture;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleDescriptor.Exports;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #685, decision Q11: the transport (chappe-http) has no public API in 1.x. Its packages are exported to Chappe's own
 * modules only, and its japicmp configuration names no package, so the API compatibility gate (#288) freezes nothing
 * of it. The checks hold for whatever descriptor and pom they are given: {@link TransportPublicApiTest} gives them
 * the real ones, {@link TransportPublicApiRulesSelfTest} fixtures that break them.
 */
final class TransportPublicApiRules {

    private static final Pattern INCLUDE = Pattern.compile("<include>\\s*([^<\\s]+)\\s*</include>");

    private static final Pattern SKIP_FALSE = Pattern.compile("<japicmp\\.skip>\\s*false\\s*</japicmp\\.skip>");

    private TransportPublicApiRules() {}

    /** The packages the module exports to every module, without a {@code to} clause. */
    static List<String> unqualifiedExports(ModuleDescriptor module) {
        return module.exports().stream()
                .filter(export -> !export.isQualified())
                .map(Exports::source)
                .sorted()
                .toList();
    }

    /** What a qualified export names as its readers, outside Chappe's own modules (a third party would read it). */
    static List<String> exportTargetsOutsideChappe(ModuleDescriptor module) {
        return module.exports().stream()
                .filter(Exports::isQualified)
                .flatMap(export -> export.targets().stream().map(target -> export.source() + " to " + target))
                .filter(export ->
                        !export.substring(export.indexOf(" to ") + 4).startsWith("io.vidocq.transport.chappe."))
                .sorted()
                .toList();
    }

    /** The packages a pom hands to the API compatibility report ({@code <include>} of its japicmp configuration). */
    static List<String> japicmpIncludes(String pom) {
        Matcher matcher = INCLUDE.matcher(pom);
        List<String> includes = new java.util.ArrayList<>();
        while (matcher.find()) {
            includes.add(matcher.group(1));
        }
        return includes;
    }

    /** Whether a pom turns the API compatibility report on for its module ({@code japicmp.skip} set to false). */
    static boolean japicmpEnabled(String pom) {
        return SKIP_FALSE.matcher(pom).find();
    }
}

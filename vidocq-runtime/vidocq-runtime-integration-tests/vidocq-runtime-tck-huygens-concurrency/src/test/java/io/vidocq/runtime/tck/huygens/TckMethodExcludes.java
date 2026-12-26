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
package io.vidocq.runtime.tck.huygens;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Enforces the method-level lines ({@code com.example.Class#method}) of {@code tck-excludes.txt}.
 *
 * <p>Surefire's {@code excludesFile} only matches whole classes when it scans the TCK jar, so the
 * methods this runtime cannot run — an EJB injection inside a web-vehicle method, the runtime
 * having no EJB container — are vetoed here instead. The condition auto-registers through the
 * JUnit Jupiter ServiceLoader mechanism (see the matching file in {@code META-INF/services}).
 */
public final class TckMethodExcludes implements ExecutionCondition {

    private static final Set<String> EXCLUDED_METHODS = load();

    private static Set<String> load() {
        InputStream stream = TckMethodExcludes.class.getResourceAsStream("/tck-excludes.txt");
        if (stream == null) {
            throw new IllegalStateException("tck-excludes.txt is missing from the test classpath");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return reader.lines()
                    .map(String::trim)
                    .filter(line -> line.indexOf('#') > 0)
                    .collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new IllegalStateException("cannot read tck-excludes.txt", e);
        }
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (context.getTestMethod().isPresent()) {
            String key = context.getRequiredTestClass().getName() + "#" + context.getRequiredTestMethod().getName();
            if (EXCLUDED_METHODS.contains(key)) {
                return ConditionEvaluationResult.disabled(
                        "excluded by tck-excludes.txt (see the reason comment above the line)");
            }
        }
        return ConditionEvaluationResult.enabled("not excluded by tck-excludes.txt");
    }
}

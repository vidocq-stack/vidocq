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

package io.vidocq.jakartaee.peano.bench;

import java.nio.file.Files;
import java.nio.file.Path;
import io.vidocq.jakartaee.peano.compiler.ExpressionCompiler;

/** Build lifecycle entry point; the compiler is absent from benchmark execution. */
public final class GenerateExpression {
    private GenerateExpression() {}
    public static void main(String[] arguments) throws Exception {
        for (String fixture:Fixtures.CASES) {
            String name=Fixtures.binaryName(fixture);
            Path output=Path.of(arguments[0]).resolve(name.replace('.','/')+".class");
            Files.createDirectories(output.getParent());
            Files.write(output,ExpressionCompiler.compile(name,Fixtures.source(fixture)));
        }
    }
}

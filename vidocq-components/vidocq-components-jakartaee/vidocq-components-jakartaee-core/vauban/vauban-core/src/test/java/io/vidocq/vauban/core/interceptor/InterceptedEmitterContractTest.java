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
package io.vidocq.vauban.core.interceptor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the intercepted subclass emitted as bytecode declares for the containers that meet it. */
@DisplayName("InterceptedEmitter — @Vetoed, like the source subclass")
class InterceptedEmitterContractTest {

    @Test
    @DisplayName("the emitted subclass is annotated @Vetoed: it inherits the bean's scope, and is no second bean")
    void vetoed() {
        var shape = new InterceptedShape("com.example.MyService", List.of(new CtorShape(List.of())),
                List.of(new MethodShape("run", TypeRef.ofVoid(), List.of())));

        var model = ClassFile.of().parse(InterceptedEmitter.emit(shape));

        var annotations = model.findAttribute(Attributes.runtimeVisibleAnnotations()).orElseThrow().annotations();
        assertEquals(List.of("Ljakarta/enterprise/inject/Vetoed;"),
                annotations.stream().map(annotation -> annotation.className().stringValue()).toList());
    }
}

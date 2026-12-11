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
package io.vidocq.runtime.junit;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Stereotype;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Starts the application in the JVM of the test, in its Vauban application layer as in production, and makes the
 * test instance a bean of it, as {@code @QuarkusTest} does: {@code @Inject}, qualifiers and {@code @ConfigProperty}
 * work in the test class. {@link VidocqApplication} and {@link VidocqUrl} parameters reach it over HTTP, on
 * {@code 127.0.0.1} and a free port. The test classes of one configuration share one start, which ends with the
 * test run; another {@link #properties()} restarts the application.
 *
 * <p>A stereotype carrying {@code @Dependent}: the Vauban processor makes each annotated class a bean when it
 * compiles the tests, next to the main beans of its package (a package without a main bean gets no test bean). A
 * test that runs the application in a JVM of its own, a packaged one or with JVM options, uses
 * {@link VidocqIntegrationTest}.</p>
 */
// A stereotype carries a scope: the rule against a scope on an annotation type is about interfaces and classes.
@SuppressWarnings("InjectScopeAnnotationOnInterfaceOrAbstractClass")
@Stereotype
@Dependent
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@ExtendWith(VidocqTestExtension.class)
public @interface VidocqTest {

    /**
     * Configuration properties of the application, {@code key=value} each, above every other source; scoped to its
     * start, the other tests of the JVM do not see them. A key that acts only when a JVM starts ({@code java.*},
     * {@code jdk.*}, {@code sun.*}) is refused: it needs {@link VidocqIntegrationTest}.
     */
    String[] properties() default {};
}

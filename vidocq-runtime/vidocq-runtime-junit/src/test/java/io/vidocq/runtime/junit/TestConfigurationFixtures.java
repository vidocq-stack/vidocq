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

/*
 * Top-level classes on purpose: TestConfiguration reads a nested class's enclosing class when the nested one has no
 * annotation of its own.
 */

@VidocqTest(properties = {"b=2", "a=1"})
class ConfiguredFixture {
}

@VidocqTest(properties = {"a=1", "b=2"})
class SameConfigurationOtherOrderFixture {
}

@VidocqTest
class DefaultConfigurationFixture {
}

class PlainFixture {
}

@VidocqTest(properties = "x=1")
class ExplodingFixture {
    private static final boolean EXPLODE = Boolean.parseBoolean("true");

    static {
        if (EXPLODE) {
            throw new IllegalStateException("initialised");
        }
    }
}

class SubclassFixture extends ConfiguredFixture {
}

@VidocqTest(properties = "outer=1")
class OuterFixture {
    static class Inner {
    }
}

@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
@VidocqTest(properties = "composed=1")
@interface ComposedFixtureAnnotation {
}

@ComposedFixtureAnnotation
class ComposedFixture {
}

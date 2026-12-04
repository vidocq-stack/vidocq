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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PomEditorTest {

    private static final String POM_WITH_DEPS = """
            <project>
                <artifactId>app</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>io.vidocq.runtime</groupId>
                        <artifactId>vidocq-runtime-core</artifactId>
                    </dependency>
                </dependencies>
            </project>
            """;

    private static final ExtensionCoordinate KNOCK = new ExtensionCoordinate(
            "io.vidocq.runtime.extensions.microprofile", "vidocq-runtime-knock-health-extension");

    @Test
    void addInsertsBeforeClosingDependencies() {
        PomEditor.Result r = PomEditor.add(POM_WITH_DEPS, KNOCK);
        assertTrue(r.changed());
        assertTrue(r.pom().contains("vidocq-runtime-knock-health-extension"));
        // new dependency sits before </dependencies> and after the existing one
        int core = r.pom().indexOf("vidocq-runtime-core");
        int knock = r.pom().indexOf("vidocq-runtime-knock-health-extension");
        int close = r.pom().indexOf("</dependencies>");
        assertTrue(core < knock && knock < close);
        // existing content preserved
        assertTrue(r.pom().contains("<artifactId>app</artifactId>"));
        // result parses and now contains the coordinate
        assertTrue(PomDependencies.contains(r.pom(), KNOCK));
    }

    @Test
    void addIsIdempotent() {
        PomEditor.Result once = PomEditor.add(POM_WITH_DEPS, KNOCK);
        PomEditor.Result twice = PomEditor.add(once.pom(), KNOCK);
        assertFalse(twice.changed());
        assertEquals(once.pom(), twice.pom());
    }

    @Test
    void addCreatesDependenciesBlockWhenAbsent() {
        String pom = """
                <project>
                    <artifactId>app</artifactId>
                </project>
                """;
        PomEditor.Result r = PomEditor.add(pom, KNOCK);
        assertTrue(r.changed());
        assertTrue(r.pom().contains("<dependencies>"));
        assertTrue(r.pom().contains("</dependencies>"));
        assertTrue(PomDependencies.contains(r.pom(), KNOCK));
        int deps = r.pom().indexOf("<dependencies>");
        int proj = r.pom().indexOf("</project>");
        assertTrue(deps < proj);
    }

    @Test
    void removeDeletesMatchingBlock() {
        String withKnock = PomEditor.add(POM_WITH_DEPS, KNOCK).pom();
        PomEditor.Result r = PomEditor.remove(withKnock, KNOCK);
        assertTrue(r.changed());
        assertFalse(r.pom().contains("vidocq-runtime-knock-health-extension"));
        // the core dependency is untouched
        assertTrue(PomDependencies.contains(r.pom(),
                new ExtensionCoordinate("io.vidocq.runtime", "vidocq-runtime-core")));
    }

    @Test
    void removeIsNoOpWhenAbsent() {
        PomEditor.Result r = PomEditor.remove(POM_WITH_DEPS, KNOCK);
        assertFalse(r.changed());
        assertEquals(POM_WITH_DEPS, r.pom());
    }

    @Test
    void removeDoesNotTouchDependencyManagement() {
        String pom = """
                <project>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>io.vidocq.runtime</groupId>
                                <artifactId>vidocq-runtime-core</artifactId>
                                <version>1.0</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-core</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """;
        ExtensionCoordinate core = new ExtensionCoordinate("io.vidocq.runtime", "vidocq-runtime-core");
        PomEditor.Result r = PomEditor.remove(pom, core);
        assertTrue(r.changed());
        // the managed entry (with <version>) survives, project-level one is gone
        assertTrue(r.pom().contains("<version>1.0</version>"));
        assertFalse(PomDependencies.contains(r.pom(), core));
    }

    @Test
    void addThrowsOnPomWithoutProjectClose() {
        assertThrows(IllegalArgumentException.class,
                () -> PomEditor.add("<project><artifactId>x</artifactId>", KNOCK));
    }

    @Test
    void roundTripAddRemoveRestoresOriginal() {
        String added = PomEditor.add(POM_WITH_DEPS, KNOCK).pom();
        String removed = PomEditor.remove(added, KNOCK).pom();
        assertEquals(POM_WITH_DEPS, removed);
    }

    /** BUG-20261023-07: remove left the empty {@code <dependencies>} that add created. */
    @Test
    void removeDropsTheDependenciesBlockAddCreated() {
        String pom = """
                <project>
                    <artifactId>app</artifactId>
                </project>
                """;

        String added = PomEditor.add(pom, KNOCK, "0.4.0").pom();

        assertEquals(pom, PomEditor.remove(added, KNOCK).pom());
    }

    private static final String MANAGED_FIRST = """
            <project>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-core</artifactId>
                            <version>1.0</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            %s</project>
            """;

    /** BUG-20261023-08: add wrote into the first {@code </dependencies>}, the dependencyManagement's. */
    @Test
    void addGoesToTheProjectDependenciesAfterADependencyManagement() {
        String pom = MANAGED_FIRST.formatted("""
                    <dependencies>
                        <dependency>
                            <groupId>io.vidocq.runtime</groupId>
                            <artifactId>vidocq-runtime-core</artifactId>
                        </dependency>
                    </dependencies>
                """);

        PomEditor.Result r = PomEditor.add(pom, KNOCK, "0.4.0");

        assertTrue(PomDependencies.contains(r.pom(), KNOCK), r.pom());
        String managed = r.pom().substring(0, r.pom().indexOf("</dependencyManagement>"));
        assertFalse(managed.contains("knock"), r.pom());
        assertEquals(pom, PomEditor.remove(r.pom(), KNOCK).pom());
    }

    /** BUG-20261023-08: with only a dependencyManagement, add creates the project's own {@code <dependencies>}. */
    @Test
    void addCreatesTheProjectDependenciesNextToADependencyManagement() {
        String pom = MANAGED_FIRST.formatted("");

        PomEditor.Result r = PomEditor.add(pom, KNOCK, "0.4.0");

        assertTrue(PomDependencies.contains(r.pom(), KNOCK), r.pom());
        assertFalse(r.pom().substring(0, r.pom().indexOf("</dependencyManagement>")).contains("knock"), r.pom());
        assertEquals(pom, PomEditor.remove(r.pom(), KNOCK).pom());
    }

    @Test
    void addPinsTheGivenVersion() {
        PomEditor.Result r = PomEditor.add(POM_WITH_DEPS, KNOCK, "0.4.0");

        String added = r.pom().substring(r.pom().indexOf("vidocq-runtime-knock-health-extension"));
        assertTrue(added.substring(0, added.indexOf("</dependency>")).contains("<version>0.4.0</version>"),
                "pom was:\n" + r.pom());
    }

    // -------------------------------------------------------------------------
    // The plugin and the properties (Vidocq/vidocq#938)
    // -------------------------------------------------------------------------

    private static final String SMALL = "<project>\n  <artifactId>a</artifactId>\n%s</project>\n";

    @Test
    void aPropertyGoesAfterTheOthersWithTheirIndentation() {
        String pom = SMALL.formatted("  <properties>\n      <a>1</a>\n  </properties>\n");

        assertEquals(SMALL.formatted("  <properties>\n      <a>1</a>\n      <b>2</b>\n  </properties>\n"),
                PomEditor.addProperty(pom, "b", "2").pom());
        assertFalse(PomEditor.addProperty(pom, "a", "2").changed(), "the pom sets it: its value stays");
    }

    /** The comment at the end of the line stays with the property it is about. */
    @Test
    void aPropertyKeepsTheCommentOfTheOneBefore() {
        String pom = SMALL.formatted("  <properties>\n    <a>1</a> <!-- one -->\n  </properties>\n");

        assertEquals(SMALL.formatted("  <properties>\n    <a>1</a> <!-- one -->\n    <b>2</b>\n  </properties>\n"),
                PomEditor.addProperty(pom, "b", "2").pom());
    }

    /** A pom on one line stays one: what is added starts a line of its own, inside {@code <project>}. */
    @Test
    void aPomOnOneLineStaysWellFormed() {
        String pom = PomEditor.add("<project><artifactId>a</artifactId></project>", KNOCK, null).pom();
        pom = PomEditor.addPlugin(pom, DevServiceWiring.PLUGIN, null, true).pom();
        pom = PomEditor.addProperty(pom, "b", "2").pom();

        assertTrue(PomDependencies.contains(pom, KNOCK), pom);
        assertTrue(PomDependencies.codegenWiredByPlugin(pom), pom);
    }

    @Test
    void emptyPropertiesAreFilled() {
        for (String empty : new String[] {"  <properties/>\n", "  <properties>\n  </properties>\n"}) {
            assertEquals(SMALL.formatted("  <properties>\n    <b>2</b>\n  </properties>\n").replaceAll("\\s+", ""),
                    PomEditor.addProperty(SMALL.formatted(empty), "b", "2").pom().replaceAll("\\s+", ""), empty);
        }
    }

    @Test
    void thePropertiesAreCreatedAfterTheCoordinates() {
        assertEquals(SMALL.formatted("  <properties>\n    <b>2</b>\n  </properties>\n").replaceAll("\\s+", ""),
                PomEditor.addProperty(SMALL.formatted(""), "b", "2").pom().replaceAll("\\s+", ""));
        assertThrows(IllegalArgumentException.class, () -> PomEditor.addProperty("<project/>", "b", "2"));
    }

    @Test
    void aPluginThePomDeclaresIsNotDeclaredTwice() {
        String declared = PomEditor.addPlugin(SMALL.formatted(""), DevServiceWiring.PLUGIN, "0.4.0", true).pom();

        assertTrue(declared.contains("<extensions>true</extensions>"), declared);
        assertFalse(PomEditor.addPlugin(declared, DevServiceWiring.PLUGIN, "0.5.0", true).changed());
    }
}

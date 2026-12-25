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
package io.vidocq.archrules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The descriptor check compares a hand-written {@code plugin.xml} with the annotations of the mojos, fact by fact, so
 * that it fails on each kind of drift. The fixture mojos are in {@code fixture.plugin}, their descriptor in
 * {@code fixture/plugin.xml}.
 */
class PluginDescriptorsTest {

    private static final Path CLASSES = Path.of("target", "test-classes");
    private static final String FIXTURE = "io.vidocq.archrules.fixture.plugin.FixtureMojo";
    private static final String FORKING = "io.vidocq.archrules.fixture.plugin.ForkingMojo";

    @TempDir
    Path work;

    @Test
    void aDescriptorThatSaysWhatTheAnnotationsSayHasNoDifference() throws IOException {
        assertEquals(List.of(), PluginDescriptors.differences(CLASSES, descriptor(fixture())));
    }

    @Test
    void aParameterTypeThatDiffersIsReported() throws IOException {
        String fixture = fixture();
        int at = fixture.indexOf("<type>java.util.List</type>");
        String changed = fixture.substring(0, at) + "<type>java.lang.String</type>"
                + fixture.substring(at + "<type>java.util.List</type>".length());

        assertEquals(List.of("goal fixture, parameter includes: type is java.lang.String in plugin.xml, java.util.List"
                        + " in " + FIXTURE),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aMissingParameterAndAnUnknownOneAreReported() throws IOException {
        String changed = fixture().replace("<name>includes</name>", "<name>excludes</name>");

        assertEquals(List.of(
                        "goal fixture: parameter excludes is in plugin.xml, not a @Parameter of " + FIXTURE,
                        "goal fixture: parameter includes is a @Parameter of " + FIXTURE + ", not in plugin.xml"),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aUserPropertyADefaultAndTheEditableFlagThatDifferAreReported() throws IOException {
        String changed = fixture()
                .replace("${fixture.scope}", "${fixture.theScope}")
                .replace("default-value=\"false\">${fixture.skip}", "default-value=\"true\">${fixture.skip}")
                .replace("<required>true</required>\n          <editable>false</editable>",
                        "<required>true</required>\n          <editable>true</editable>");

        assertEquals(List.of(
                        "goal fixture, parameter project: editable is true in plugin.xml, false in " + FIXTURE,
                        "goal fixture, parameter scope: property is ${fixture.theScope} in plugin.xml, ${fixture.scope}"
                                + " in " + FIXTURE,
                        "goal fixture, parameter skip: default-value is true in plugin.xml, false in " + FIXTURE),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aConfigurationThatTheAnnotationsDoNotGiveIsReported() throws IOException {
        String changed = inFirstConfiguration(
                "<includes implementation=\"java.util.List\">${fixture.includes}</includes>");

        assertEquals(List.of(
                        "goal fixture, parameter includes: implementation is java.util.List in plugin.xml, none in "
                                + FIXTURE,
                        "goal fixture, parameter includes: property is ${fixture.includes} in plugin.xml, none in "
                                + FIXTURE),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aMojoAttributeThatDiffersIsReportedAndAMissingOneTakesTheDefaultOfMaven() throws IOException {
        String changed = fixture()
                .replace("<phase>process-classes</phase>", "<phase>compile</phase>")
                .replace("<threadSafe>true</threadSafe>", "")
                .replace("<instantiationStrategy>singleton</instantiationStrategy>", "");

        assertEquals(List.of(
                        "goal bare: instantiationStrategy is per-lookup in plugin.xml, singleton in"
                                + " io.vidocq.archrules.fixture.plugin.BareMojo",
                        "goal fixture: phase is compile in plugin.xml, process-classes in " + FIXTURE,
                        "goal fixture: threadSafe is false in plugin.xml, true in " + FIXTURE),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aRequirementThatDiffersIsReported() throws IOException {
        String changed = fixture().replace("<role-hint>fixture</role-hint>", "<role-hint>other</role-hint>");

        assertEquals(List.of("goal fixture: requirements are [helper=java.lang.Runnable:other] in plugin.xml,"
                        + " [helper=java.lang.Runnable:fixture] in " + FIXTURE),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aGoalWithoutAMojoAndAMojoWithoutAGoalAreReported() throws IOException {
        String changed = fixture().replace("<goal>bare</goal>", "<goal>naked</goal>");

        assertEquals(List.of(
                        "goal bare: @Mojo of io.vidocq.archrules.fixture.plugin.BareMojo, not in plugin.xml",
                        "goal naked: in plugin.xml, no @Mojo class of that name"),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void anImplementationThatIsNotTheMojoClassIsReported() throws IOException {
        String changed = fixture().replace("<implementation>io.vidocq.archrules.fixture.plugin.BareMojo",
                "<implementation>io.vidocq.archrules.fixture.plugin.Other");

        assertEquals(List.of("goal bare: implementation is io.vidocq.archrules.fixture.plugin.Other in plugin.xml,"
                        + " io.vidocq.archrules.fixture.plugin.BareMojo in io.vidocq.archrules.fixture.plugin.BareMojo"),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aForkedLifecycleIsComparedWithExecute() throws IOException {
        String changed = fixture()
                .replace("<executePhase>process-classes</executePhase>", "<executePhase>compile</executePhase>")
                .replace("<instantiationStrategy>singleton</instantiationStrategy>",
                        "<instantiationStrategy>singleton</instantiationStrategy>\n      <executeGoal>other</executeGoal>");

        assertEquals(List.of(
                        "goal bare: executeGoal is other in plugin.xml, none in io.vidocq.archrules.fixture.plugin.BareMojo",
                        "goal forking: executePhase is compile in plugin.xml, process-classes in " + FORKING),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aFieldInjectedWithInjectIsARequirementAndItsNameIsTheHint() throws IOException {
        String changed = fixture().replace("<role-hint>forking</role-hint>", "");

        assertEquals(List.of("goal forking: requirements are [executor=java.util.concurrent.Executor,"
                        + " runner=java.lang.Runnable] in plugin.xml, [executor=java.util.concurrent.Executor,"
                        + " runner=java.lang.Runnable:forking] in " + FORKING),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    /** Maven skips an empty default value: the fixture writes {@code default-value=""} for a parameter without one. */
    @Test
    void anEmptyDefaultValueIsNoDefaultButAnyOtherIsOne() throws IOException {
        String changed = fixture().replace("default-value=\"\">${forking.args}", "default-value=\"x\">${forking.args}");

        assertEquals(List.of(), PluginDescriptors.differences(CLASSES, descriptor(fixture())));
        assertEquals(List.of("goal forking, parameter args: default-value is x in plugin.xml, none in " + FORKING),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    /** Maven injects an {@code @Inject} field itself, a requirement or not: a requirement of no field is reported. */
    @Test
    void aFieldInjectedWithInjectMayBeLeftOutOfTheRequirements() throws IOException {
        String requirement = """
                        <requirement>
                          <role>java.util.concurrent.Executor</role>
                          <field-name>executor</field-name>
                        </requirement>
                """;
        String fixture = fixture();
        assertTrue(fixture.contains(requirement), "the fixture names the executor requirement");

        assertEquals(List.of(), PluginDescriptors.differences(CLASSES, descriptor(fixture.replace(requirement, ""))));
        assertEquals(List.of("goal forking: requirements are [executor=java.util.concurrent.Executor, other=java.lang"
                        + ".Runnable, runner=java.lang.Runnable:forking] in plugin.xml, [executor=java.util.concurrent"
                        + ".Executor, runner=java.lang.Runnable:forking] in " + FORKING),
                PluginDescriptors.differences(CLASSES, descriptor(fixture.replace(requirement, requirement
                        + requirement.replace("java.util.concurrent.Executor", "java.lang.Runnable")
                        .replace("<field-name>executor", "<field-name>other")))));
    }

    @Test
    void anEmptyConfigurationEntryOfAnotherTypeIsReported() throws IOException {
        String changed = fixture().replace("<excludes implementation=\"java.util.List\"/>",
                "<excludes implementation=\"java.util.Set\"/>");

        assertEquals(List.of("goal forking, parameter excludes: implementation is java.util.Set in plugin.xml, none in "
                        + FORKING),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void aConfigurationEntryWithoutAParameterIsReported() throws IOException {
        String changed = inFirstConfiguration("<stray implementation=\"java.lang.String\">${fixture.stray}</stray>");

        assertEquals(List.of("goal fixture: configuration stray is in plugin.xml, not a parameter of it"),
                PluginDescriptors.differences(CLASSES, descriptor(changed)));
    }

    @Test
    void theAssertionFailsWithEveryDifferenceAndPassesOnATrueDescriptor() throws IOException {
        Path classes = Files.createDirectories(work.resolve("classes"));
        Path written = classes.resolve(PluginDescriptors.DESCRIPTOR);
        Files.createDirectories(written.getParent());
        copyFixtureClasses(classes);
        Files.writeString(written, fixture(), StandardCharsets.UTF_8);
        PluginDescriptors.assertDescribesTheMojos(classes);

        Files.writeString(written, fixture().replace("<phase>process-classes</phase>", ""), StandardCharsets.UTF_8);
        AssertionError error = assertThrows(AssertionError.class, () -> PluginDescriptors.assertDescribesTheMojos(classes));
        assertTrue(error.getMessage().contains("goal fixture: phase is none in plugin.xml, process-classes in "),
                error.getMessage());
    }

    @Test
    void classesWithoutAMojoOrWithoutADescriptorFail() throws IOException {
        Path empty = Files.createDirectories(work.resolve("empty"));
        Files.createDirectories(empty.resolve("META-INF/maven"));
        Files.writeString(empty.resolve(PluginDescriptors.DESCRIPTOR), "<plugin><mojos/></plugin>");

        AssertionError none = assertThrows(AssertionError.class, () -> PluginDescriptors.assertDescribesTheMojos(empty));
        assertTrue(none.getMessage().contains("no @Mojo class"), none.getMessage());
        assertThrows(IOException.class, () -> PluginDescriptors.assertDescribesTheMojos(work.resolve("missing")));
    }

    @Test
    void aDescriptorWithADoctypeIsRefused() throws IOException {
        Path withDoctype = descriptor(fixture().replace("<plugin>", "<!DOCTYPE plugin [<!ENTITY x \"y\">]>\n<plugin>"));

        assertThrows(IOException.class, () -> PluginDescriptors.differences(CLASSES, withDoctype));
    }

    private static String fixture() throws IOException {
        return Files.readString(CLASSES.resolve("fixture/plugin.xml"), StandardCharsets.UTF_8);
    }

    /** The fixture with {@code entry} added to the configuration of its first mojo, {@code fixture}. */
    private static String inFirstConfiguration(String entry) throws IOException {
        String fixture = fixture();
        int at = fixture.indexOf("<configuration>") + "<configuration>".length();
        return fixture.substring(0, at) + "\n        " + entry + fixture.substring(at);
    }

    private Path descriptor(String content) throws IOException {
        Path file = work.resolve("plugin.xml");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static void copyFixtureClasses(Path classes) throws IOException {
        Path from = CLASSES.resolve("io/vidocq/archrules/fixture/plugin");
        Path to = Files.createDirectories(classes.resolve("io/vidocq/archrules/fixture/plugin"));
        try (var files = Files.list(from)) {
            for (Path file : files.toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }
}

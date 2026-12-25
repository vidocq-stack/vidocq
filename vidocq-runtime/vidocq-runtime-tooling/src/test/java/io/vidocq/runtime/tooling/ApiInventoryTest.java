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
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.spi.ToolProvider;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The inventory of the configuration keys and the Maven plugin parameters that the 1.x compatibility promise freezes
 * (Vidocq/vidocq#288): one sorted line per fact, read from the key descriptions of the jars and the descriptors of the
 * plugins, the same bytes from two runs on the same inputs.
 */
class ApiInventoryTest {

    private static final String KEYS = "META-INF/vidocq/config-user-keys.properties";
    private static final String DESCRIPTOR = "META-INF/maven/plugin.xml";

    private static final String PLUGIN = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plugin>
                <groupId>com.acme</groupId>
                <artifactId>acme-maven-plugin</artifactId>
                <version>@project.version@</version>
                <mojos>
                    <mojo>
                        <goal>run</goal>
                        <parameters>
                            <parameter><name>project</name><type>org.apache.maven.project.MavenProject</type><required>true</required><editable>false</editable><description>The project</description></parameter>
                            <parameter><name>port</name><type>int</type><required>false</required><editable>true</editable><description>The port</description></parameter>
                            <parameter><name>outputFile</name><type>java.io.File</type><required>true</required><description>Where</description></parameter>
                            <parameter><name>mode</name><type>java.lang.String</type><required>false</required><editable>true</editable><description>The mode</description></parameter>
                        </parameters>
                        <configuration>
                            <project implementation="org.apache.maven.project.MavenProject" default-value="${project}"/>
                            <port implementation="int" default-value="8080">${acme.port}</port>
                            <outputFile implementation="java.io.File" default-value="${project.build.directory}/out.txt"/>
                        </configuration>
                    </mojo>
                    <mojo>
                        <goal>clean</goal>
                    </mojo>
                </mojos>
            </plugin>
            """;

    @TempDir
    Path dir;

    @Test
    void theKeysOfAJarAreOneLineEachWithTheFactsThatFreezeThem() throws IOException {
        Path jar = jar("acme.jar", KEYS, """
                format=1
                vidocq.launch.mode|values=auto,dev,test,prod
                vidocq.launch.mode|default=auto
                vidocq.launch.mode|doc=How the application starts
                vidocq.devconsole.port|type=int
                vidocq.devconsole.port|default=8888
                vidocq.devconsole.port|doc=The port of the dev console
                vidocq.acme.secret|required=true
                vidocq.acme.old|deprecated=true
                """);

        ApiInventory inventory = ApiInventory.of(List.of(jar), List.of());

        assertEquals(List.of(), inventory.problems());
        assertEquals(List.of(
                "format=1",
                "key|vidocq.acme.old|deprecated=true",
                "key|vidocq.acme.secret|required=true",
                "key|vidocq.devconsole.port|type=int|default=8888",
                "key|vidocq.launch.mode|values=auto,dev,test,prod|default=auto"), inventory.lines(),
                "the doc is left out: a doc changed is a compatible change");
    }

    @Test
    void theKeysOfADirectoryAreReadAsThoseOfAJar() throws IOException {
        Path resources = dir.resolve("resources");
        Files.createDirectories(resources.resolve("META-INF/vidocq"));
        Files.writeString(resources.resolve(KEYS), "format=1\nvidocq.acme.port|type=int\n");

        ApiInventory inventory = ApiInventory.of(List.of(resources), List.of());

        assertEquals(List.of("format=1", "key|vidocq.acme.port|type=int"), inventory.lines());
    }

    @Test
    void theParametersOfAPluginAreOneLineEachAndItsGoalsOneLineEach() throws IOException {
        Path jar = jar("acme-maven-plugin.jar", DESCRIPTOR, PLUGIN);

        ApiInventory inventory = ApiInventory.of(List.of(), List.of(jar));

        assertEquals(List.of(), inventory.problems());
        assertEquals(List.of(
                "format=1",
                "goal|com.acme:acme-maven-plugin:clean",
                "goal|com.acme:acme-maven-plugin:run",
                "goal|com.acme:acme-maven-plugin:run|param=mode|type=java.lang.String|required=false",
                "goal|com.acme:acme-maven-plugin:run|param=outputFile|type=java.io.File|required=true"
                        + "|default=${project.build.directory}/out.txt",
                "goal|com.acme:acme-maven-plugin:run|param=port|type=int|required=false|property=acme.port"
                        + "|default=8080"), inventory.lines(),
                "a parameter that is not editable is the plugin's own, not part of what a build configures");
    }

    @Test
    void aDescriptorIsReadFromItsFileOrFromADirectoryAsFromAJar() throws IOException {
        Path classes = dir.resolve("classes");
        Files.createDirectories(classes.resolve("META-INF/maven"));
        Files.writeString(classes.resolve(DESCRIPTOR), PLUGIN);
        Path file = dir.resolve("plugin.xml");
        Files.writeString(file, PLUGIN);
        List<String> fromJar = ApiInventory.of(List.of(), List.of(jar("p.jar", DESCRIPTOR, PLUGIN))).lines();

        assertEquals(fromJar, ApiInventory.of(List.of(), List.of(classes)).lines());
        assertEquals(fromJar, ApiInventory.of(List.of(), List.of(file)).lines());
    }

    @Test
    void anExpressionThatIsNotOnePropertyIsKeptAsWritten() throws IOException {
        Path file = dir.resolve("plugin.xml");
        Files.writeString(file, """
                <plugin>
                    <groupId>com.acme</groupId>
                    <artifactId>acme-maven-plugin</artifactId>
                    <mojos><mojo><goal>run</goal>
                        <parameters><parameter><name>target</name><type>java.io.File</type><required>false</required></parameter></parameters>
                        <configuration><target implementation="java.io.File">${acme.dir}/target</target></configuration>
                    </mojo></mojos>
                </plugin>
                """);

        assertEquals("goal|com.acme:acme-maven-plugin:run|param=target|type=java.io.File|required=false"
                + "|expression=${acme.dir}/target", ApiInventory.of(List.of(), List.of(file)).lines().get(2));
    }

    @Test
    void aBarOrALineBreakInAValueIsEscapedSoThatAFactStaysOneLine() throws IOException {
        Path file = dir.resolve("plugin.xml");
        Files.writeString(file, """
                <plugin>
                    <groupId>com.acme</groupId>
                    <artifactId>acme-maven-plugin</artifactId>
                    <mojos><mojo><goal>run</goal>
                        <parameters><parameter><name>sep</name><type>java.lang.String</type><required>false</required></parameter></parameters>
                        <configuration><sep implementation="java.lang.String" default-value="a|b\\c"/></configuration>
                    </mojo></mojos>
                </plugin>
                """);

        assertEquals("goal|com.acme:acme-maven-plugin:run|param=sep|type=java.lang.String|required=false"
                + "|default=a\\|b\\\\c", ApiInventory.of(List.of(), List.of(file)).lines().get(2));
    }

    @Test
    void aWrongDescriptionIsAProblemAndNotASilentGap() throws IOException {
        Path jar = jar("acme.jar", KEYS, "format=1\nvidocq.acme.port|type=integer\n");
        Path noDescriptor = jar("empty-maven-plugin.jar", "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n");

        ApiInventory inventory = ApiInventory.of(List.of(jar), List.of(noDescriptor));

        assertEquals(2, inventory.problems().size(), inventory.problems().toString());
        assertTrue(inventory.problems().get(0).contains("integer"), inventory.problems().toString());
        assertTrue(inventory.problems().get(1).contains("empty-maven-plugin.jar"), inventory.problems().toString());
    }

    @Test
    void aDescriptorWithADoctypeIsRefused() throws IOException {
        Path file = dir.resolve("plugin.xml");
        Files.writeString(file, """
                <?xml version="1.0"?>
                <!DOCTYPE plugin [<!ENTITY x SYSTEM "file:///etc/hosts">]>
                <plugin><groupId>&x;</groupId><artifactId>a</artifactId></plugin>
                """);

        ApiInventory inventory = ApiInventory.of(List.of(), List.of(file));

        assertEquals(1, inventory.problems().size(), inventory.problems().toString());
        assertEquals(List.of("format=1"), inventory.lines());
    }

    @Test
    void twoRunsOnTheSameInputsWriteTheSameBytes() throws IOException {
        Path keys = jar("acme.jar", KEYS, "format=1\nvidocq.b|type=int\nvidocq.a|default=x\n");
        Path plugin = jar("acme-maven-plugin.jar", DESCRIPTOR, PLUGIN);
        Path first = dir.resolve("first.txt");
        Path second = dir.resolve("second.txt");

        assertEquals(0, run("--output", first.toString(), "--keys", keys.toString(), "--plugin", plugin.toString()));
        assertEquals(0, run("--plugin", plugin.toString(), "--keys", keys.toString(), "--output", second.toString()));

        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
        String text = Files.readString(first);
        assertTrue(text.startsWith("format=1\ngoal|"), text);
        assertTrue(text.endsWith("\n") && !text.contains("\r"), "one line feed after each line, on every system");
    }

    @Test
    void theToolIsFoundByItsNameAndWritesNothingWhenADescriptionIsWrong() throws IOException {
        Optional<ToolProvider> tool = ToolProvider.findFirst(ApiInventoryTool.TOOL_NAME);
        assertTrue(tool.isPresent(), "the tool is a service of java.util.spi.ToolProvider");
        Path wrong = jar("acme.jar", KEYS, "format=1\nvidocq.acme.port|type=integer\n");
        Path output = dir.resolve("api-inventory.txt");
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = tool.get().run(new PrintWriter(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8),
                new PrintWriter(err, true, StandardCharsets.UTF_8), "--output", output.toString(),
                "--keys", wrong.toString());

        assertEquals(1, code);
        assertFalse(Files.exists(output), "an inventory with a gap is no inventory");
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("integer"), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aCommandLineWithoutAnOutputIsAUsageError() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = new ApiInventoryTool().run(new PrintWriter(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8),
                new PrintWriter(err, true, StandardCharsets.UTF_8), "--keys", "x.jar");

        assertEquals(2, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("--output"), err.toString(StandardCharsets.UTF_8));
    }

    private int run(String... args) {
        return new ApiInventoryTool().run(new PrintWriter(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8),
                new PrintWriter(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8), args);
    }

    private Path jar(String name, String entry, String content) throws IOException {
        Path jar = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(entry));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return jar;
    }
}

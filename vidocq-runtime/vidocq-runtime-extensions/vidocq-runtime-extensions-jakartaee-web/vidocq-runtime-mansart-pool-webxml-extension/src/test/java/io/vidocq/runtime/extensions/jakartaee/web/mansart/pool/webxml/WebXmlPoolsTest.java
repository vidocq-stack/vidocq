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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml;

import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDeclarations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the {@code <data-source>}s of the web descriptors say to the pool extension. */
class WebXmlPoolsTest {

    private static final String SECRET = "s3cret";
    private static final String URL_ORDERS = "<url>jdbc:h2:mem:orders</url>";

    @TempDir
    private Path root;
    private Path application;
    private Path library;
    private URLClassLoader loader;

    private final List<String> logged = new ArrayList<>();
    private final WebXmlPools pools = new WebXmlPools(logged::add);

    @BeforeEach
    void deploy() throws IOException {
        application = Files.createDirectories(root.resolve("application/META-INF"));
        library = Files.createDirectories(root.resolve("library/META-INF"));
        loader = new URLClassLoader(new URL[] {application.getParent().toUri().toURL(),
                library.getParent().toUri().toURL()}, null);
    }

    @AfterEach
    void undeploy() throws IOException {
        loader.close();
    }

    private List<ResourceDefinition> declared(String... elements) throws IOException {
        Files.writeString(application.resolve("web.xml"), "<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\""
                + " version=\"6.1\">" + String.join("", elements) + "</web-app>");
        return pools.declared(loader);
    }

    private static String dataSource(String name, String... children) {
        return "<data-source><name>" + name + "</name>" + String.join("", children) + "</data-source>";
    }

    private String refused(String... elements) {
        return assertThrows(IllegalStateException.class, () -> declared(elements)).getMessage();
    }

    @Test
    void eachMemberIsTheSettingOfThePool() throws IOException {
        List<ResourceDefinition> declared = declared(dataSource("java:app/jdbc/orders",
                "<class-name>org.h2.jdbcx.JdbcDataSource</class-name>", URL_ORDERS, "<user>sa</user>",
                "<password>" + SECRET + "</password>",
                "<property><name>MODE</name><value>PostgreSQL</value></property>",
                "<property><name>EMPTY</name><value></value></property>",
                "<max-pool-size>4</max-pool-size>", "<min-pool-size>1</min-pool-size>",
                "<max-idle-time>60</max-idle-time>"));

        assertEquals(List.of(new ResourceDefinition("datasource", "java:app/jdbc/orders", "<data-source>",
                Map.of("url", "jdbc:h2:mem:orders", "user", "sa", "password", SECRET, "maxPoolSize", "4",
                        "minPoolSize", "1", "maxIdleTime", "60"),
                Map.of("MODE", "PostgreSQL", "EMPTY", ""))), declared);
    }

    @Test
    void aRelativeNameIsUnderCompEnv() throws IOException {
        assertEquals("java:comp/env/jdbc/orders", declared(dataSource("jdbc/orders", URL_ORDERS)).getFirst().name());
    }

    @Test
    void anEmptyMemberIsNotSet() throws IOException {
        assertEquals(Map.of(), declared(dataSource("jdbc/orders", "<url/>", "<user> </user>",
                "<max-pool-size/>")).getFirst().settings());
    }

    @Test
    void theFragmentsOfTheLibrariesAreRead() throws IOException {
        Files.writeString(library.resolve("web-fragment.xml"), "<web-fragment>"
                + dataSource("jdbc/library", "<url>jdbc:h2:mem:library</url>")
                + dataSource("jdbc/orders", "<url>jdbc:h2:mem:theirs</url>") + "</web-fragment>");

        List<ResourceDefinition> declared = declared(dataSource("jdbc/orders", URL_ORDERS));

        assertEquals(List.of("java:comp/env/jdbc/orders", "java:comp/env/jdbc/library"),
                declared.stream().map(ResourceDefinition::name).toList());
        assertEquals("jdbc:h2:mem:orders", declared.getFirst().settings().get("url"), "web.xml wins over a fragment");
    }

    @Test
    void theOtherElementsDeclareNoPool() throws IOException {
        assertEquals(List.of(), declared("<resource-ref><res-ref-name>jdbc/orders</res-ref-name></resource-ref>"));
        assertEquals(List.of(), pools.declared(null));
    }

    @Test
    void whatThePoolDoesNotApplyIsOneWarning() throws IOException {
        declared(dataSource("jdbc/orders", URL_ORDERS, "<server-name>db</server-name>",
                "<initial-pool-size>3</initial-pool-size>", "<max-statements>9</max-statements>",
                "<isolation-level>TRANSACTION_SERIALIZABLE</isolation-level>", "<description>x</description>",
                "<class-name>x.Y</class-name>"));

        assertEquals(List.of("The <data-source> java:comp/env/jdbc/orders of the web descriptors: the pool does"
                + " not apply initial-pool-size, isolation-level, max-statements, server-name"), logged);
    }

    @Test
    void aPasswordIsAWarningThatNamesTheKeyAndNotTheValue() throws IOException {
        String inUrl = "<url>jdbc:h2:mem:o;PASSWORD=" + SECRET + "</url>";
        String inProperty = "<property><name>Password</name><value>" + SECRET + "</value></property>";
        for (String written : List.of("<password>" + SECRET + "</password>", inUrl, inProperty,
                "<url>jdbc:postgresql://shop:" + SECRET + "@db/shop</url>")) {
            logged.clear();

            declared(dataSource("java:app/jdbc/orders", written));

            assertEquals(1, logged.size(), logged.toString());
            assertTrue(logged.getFirst().contains("vidocq.pool.jdbc/orders.password")
                    && logged.getFirst().contains("java:app/jdbc/orders"), logged.toString());
            assertFalse(logged.toString().contains(SECRET), logged.toString());
        }
        logged.clear();
        declared(dataSource("jdbc/orders", URL_ORDERS));
        assertEquals(List.of(), logged);
    }

    @Test
    void whatNoPoolCanBeRefusesTheStart() {
        String number = refused(dataSource("jdbc/orders", URL_ORDERS, "<max-pool-size>ten</max-pool-size>"));
        assertTrue(number.contains("<max-pool-size>") && number.contains("java:comp/env/jdbc/orders"), number);

        String name = refused(dataSource("java:jdbc/orders", URL_ORDERS));
        assertTrue(name.contains("java:jdbc/orders") && name.contains("java:app/jdbc/orders"), name);
    }

    @Test
    void aDescriptorThatCannotBeReadRefusesTheStart() {
        assertTrue(refused("<data-source>").contains("web descriptors"));
    }

    /** The parser quotes what follows a bare ampersand: neither the message nor a cause repeats it. */
    @Test
    void theRefusalOfAnUnreadableDescriptorQuotesNothingOfIt() {
        String element = dataSource("jdbc/orders", "<password>ab&" + SECRET + "</password>");
        var refusal = assertThrows(IllegalStateException.class, () -> declared(element));

        var trace = new StringWriter();
        refusal.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains(SECRET), trace.toString());
        assertTrue(refusal.getMessage().contains("line 1"), refusal.getMessage());
    }

    @Test
    void aNameThatEndsWithASlashRefusesTheStart() {
        assertTrue(refused(dataSource("jdbc/orders/", URL_ORDERS)).contains("java:comp/env/jdbc/orders/"));
    }

    /** The class path ignores the {@code provides} of the module. */
    @Test
    void theClassPathFindsItToo() throws IOException {
        try (var in = WebXmlPools.class.getResourceAsStream(
                "/META-INF/services/" + ResourceDeclarations.class.getName())) {
            assertEquals(WebXmlPools.class.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8).strip());
        }
    }
}

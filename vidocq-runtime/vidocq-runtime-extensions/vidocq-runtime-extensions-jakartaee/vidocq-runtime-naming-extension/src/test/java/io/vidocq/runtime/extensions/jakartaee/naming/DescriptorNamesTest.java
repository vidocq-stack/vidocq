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
package io.vidocq.runtime.extensions.jakartaee.naming;

import io.vidocq.runtime.extensions.jakartaee.naming.DescriptorEnvironment.Declared;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The environment elements of {@code web.xml}, answered under {@code java:comp/env} by a running container. */
@SuppressWarnings("BanJNDI") // tests of Vidocq's own java: naming, which deserializes nothing
class DescriptorNamesTest {

    private static final String WEB_XML = """
            <web-app version="6.1">
              <env-entry><env-entry-name>limit</env-entry-name><env-entry-type>java.lang.Integer</env-entry-type>
                <env-entry-value>42</env-entry-value></env-entry>
              <env-entry><env-entry-name>shop/limit</env-entry-name>
                <lookup-name>java:comp/env/limit</lookup-name></env-entry>
              <resource-ref><res-ref-name>jdbc/orders</res-ref-name>
                <lookup-name>java:comp/env/orders</lookup-name></resource-ref>
              <resource-ref><res-ref-name>orders</res-ref-name></resource-ref>
              <resource-ref><res-ref-name>jdbc/lost</res-ref-name></resource-ref>
              <resource-env-ref><resource-env-ref-name>jms/lost</resource-env-ref-name>
                <lookup-name>java:global/nothing</lookup-name></resource-env-ref>
              <post-construct><lifecycle-callback-class>a.B</lifecycle-callback-class>
                <lifecycle-callback-method>init</lifecycle-callback-method></post-construct>
            </web-app>""";

    /** Records what the contributor writes. */
    private static final class Section implements StartupReportSection {
        final Map<String, String> rows = new LinkedHashMap<>();
        final List<String> anomalies = new ArrayList<>();
        @Override public StartupReportSection summary(String text) { return this; }
        @Override public StartupReportSection row(String key, Object value) { rows.put(key, String.valueOf(value)); return this; }
        @Override public StartupReportSection list(String key, Collection<String> items) { return this; }
        @Override public StartupReportSection secret(String key, boolean configured) { return this; }
        @Override public StartupReportSection listener(String name, String boundBaseUri) { return this; }
        @Override public StartupReportSection route(String listener, String method, String path, String handler) { return this; }
        @Override public StartupReportSection anomaly(String code, String message, String hint) {
            anomalies.add(code + " " + message + " " + hint);
            return this;
        }
    }

    @TempDir
    Path application;

    private final NamingExtension extension = new NamingExtension();
    private final ClassLoader previous = Thread.currentThread().getContextClassLoader();
    private URLClassLoader loader;

    /** Configures the extension for an application with this {@code web.xml}, as the runtime does. */
    private void configure(String webXml) throws Exception {
        Files.createDirectories(application.resolve("WEB-INF"));
        Files.writeString(application.resolve("WEB-INF/web.xml"), webXml);
        loader = new URLClassLoader(new URL[] {application.toUri().toURL()}, previous);
        Thread.currentThread().setContextClassLoader(loader);
        extension.configure((io.vidocq.runtime.spi.config.VidocqConfig) null);
    }

    private static VaubanContainer container() throws ClassNotFoundException {
        return new VaubanContainerBuilder().addComponentProvider(new _VaubanComponents())
                .addComponentProvider(new _VaubanComponentsTests())
                // Vauban's naming service, a package-private bean the runtime finds by its index
                .addBeanClass(Class.forName("io.vidocq.jakartaee.vauban.naming.DefaultNamingService"))
                .addBeanClass(PoolNames.class).addBeanClass(DescriptorNames.class).addBeanClass(ConfiguredNames.class)
                .addBeanClass(PoolNamesContainerTest.OrdersPool.class).build();
    }

    @AfterEach
    void stop() throws Exception {
        extension.onStop();
        Thread.currentThread().setContextClassLoader(previous);
        if (loader != null) loader.close();
    }

    private static Object lookup(String name) throws Exception {
        return new InitialContext().lookup(name);
    }

    @Test
    void anEntryAnswersItsValueAndALinkWhatItNames() throws Exception {
        configure(WEB_XML);
        try (var _ = container()) {
            assertEquals(42, lookup("java:comp/env/limit"));
            assertEquals(42, lookup("java:comp/env/shop/limit"));
            assertInstanceOf(PoolNamesContainerTest.OrdersPool.class, lookup("java:comp/env/jdbc/orders"));
        }
    }

    @Test
    void anEntryOfAWebFragmentIsAnswered() throws Exception {
        Files.createDirectories(application.resolve("META-INF"));
        Files.writeString(application.resolve("META-INF/web-fragment.xml"), """
                <web-fragment xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                  <env-entry><env-entry-name>fromFragment</env-entry-name>
                    <env-entry-type>java.lang.String</env-entry-type>
                    <env-entry-value>library</env-entry-value></env-entry>
                </web-fragment>""");
        configure(WEB_XML);
        try (var _ = container()) {
            assertEquals("library", lookup("java:comp/env/fromFragment"));
            assertEquals(42, lookup("java:comp/env/limit"));
        }
    }

    @Test
    void theContextsOfTheNamesResolveRelativeOnes() throws Exception {
        configure(WEB_XML);
        try (var _ = container()) {
            assertEquals(42, ((javax.naming.Context) lookup("java:comp/env/shop")).lookup("limit"));
        }
    }

    @Test
    void aNameOfVidocqPropertiesWins() throws Exception {
        configure(WEB_XML);
        ConfiguredNames.declare(Map.of("java:comp/env/limit", "java:comp/env/orders"));
        try (var _ = container()) {
            assertInstanceOf(PoolNamesContainerTest.OrdersPool.class, lookup("java:comp/env/limit"));
        }
    }

    @Test
    void aNameOfTheDescriptorsWinsOverThePoolOfThatName() throws Exception {
        configure("""
                <web-app version="6.1"><env-entry><env-entry-name>orders</env-entry-name>
                <env-entry-type>java.lang.String</env-entry-type><env-entry-value>mine</env-entry-value></env-entry>
                </web-app>""");
        try (var _ = container()) {
            assertEquals("mine", lookup("java:comp/env/orders"));
        }
    }

    @Test
    void aLinkNothingAnswersNamesBothNames() throws Exception {
        configure(WEB_XML);
        try (var _ = container()) {
            var e = assertThrows(NameNotFoundException.class, () -> lookup("java:comp/env/jms/lost"));
            assertTrue(e.getMessage().contains("java:comp/env/jms/lost"), e.getMessage());
            assertTrue(e.getMessage().contains("java:global/nothing"), e.getMessage());
        }
    }

    @Test
    void theReportNamesWhatNothingAnswersAndNoValue() throws Exception {
        configure(WEB_XML);
        try (var _ = container()) {
            extension.onStart(null);
        }
        var section = new Section();
        extension.contribute(null, section);

        assertEquals(3, section.anomalies.size(), section.anomalies::toString);
        assertTrue(section.anomalies.get(0).startsWith("NAMING-001 "), section.anomalies.get(0));
        assertTrue(section.anomalies.get(0).contains("<resource-ref> java:comp/env/jdbc/lost"), section.anomalies.get(0));
        assertTrue(section.anomalies.get(0).contains("vidocq.naming.comp/env/jdbc/lost"), section.anomalies.get(0));
        assertTrue(section.anomalies.get(1).contains("<resource-env-ref> java:comp/env/jms/lost"), section.anomalies.get(1));
        assertTrue(section.anomalies.get(2).startsWith("NAMING-002 "), section.anomalies.get(2));
        assertTrue(section.anomalies.get(2).contains("a.B.init"), section.anomalies.get(2));
        assertEquals("<env-entry>, java.lang.Integer", section.rows.get("java:comp/env/limit"));
        assertEquals("java:comp/env/orders", section.rows.get("java:comp/env/jdbc/orders"));
        assertFalse(section.rows.containsValue("42"), section.rows::toString);
    }

    @Test
    void aDataSourceOutsideCompEnvIsItsPool() throws Exception {
        configure("<web-app version=\"6.1\"><data-source><name>java:app/orders</name></data-source></web-app>");
        try (var _ = container()) {
            assertInstanceOf(PoolNamesContainerTest.OrdersPool.class, lookup("java:app/orders"));
        }
    }

    /** vidocq.naming would name the data source, and open no pool. */
    @Test
    void aDataSourceNothingOpensNamesTheExtensionThatDoes() throws Exception {
        configure("<web-app version=\"6.1\"><data-source><name>java:app/jdbc/lost</name></data-source></web-app>");
        try (var _ = container()) {
            extension.onStart(null);
        }
        var section = new Section();
        extension.contribute(null, section);

        assertEquals(1, section.anomalies.size(), section.anomalies::toString);
        String anomaly = section.anomalies.getFirst();
        assertTrue(anomaly.startsWith("NAMING-001 ") && anomaly.contains("java:app/jdbc/lost"), anomaly);
        assertTrue(anomaly.contains("vidocq-runtime-mansart-pool-webxml-extension")
                && anomaly.contains("vidocq-runtime-mansart-pool-datasources-codegen"), anomaly);
        assertFalse(anomaly.contains("vidocq.naming."), anomaly);
    }

    @Test
    void aWrongEntryFailsTheStart() {
        String wrong = WEB_XML.replace(">42<", ">many<");
        var e = assertThrows(IllegalStateException.class, () -> configure(wrong));
        assertTrue(e.getMessage().contains("<env-entry> 'limit'"), e.getMessage());
    }

    @Test
    void aStopForgetsTheNames() throws Exception {
        configure(WEB_XML);
        extension.onStop();
        assertFalse(DescriptorNames.declares("java:comp/env/limit"));
    }

    @Test
    void theDeclaredNamesAreThoseOfTheDescriptorsAlone() {
        DescriptorNames.declare(DescriptorEnvironment.of(
                List.of(new Declared("env-entry", "a", "java.lang.String", "x", null)), previous));
        assertTrue(DescriptorNames.declares("java:comp/env/a"));
        ConfiguredNames.declare(Map.of("java:comp/env/a", "java:comp/env/b"));
        assertFalse(DescriptorNames.declares("java:comp/env/a"));
    }

    /** The start fails with the place of the error, and with none of the text of the descriptor. */
    @Test
    void aMalformedDescriptorFailsTheStartAndQuotesNothing() {
        var refusal = assertThrows(IllegalStateException.class, () -> configure("""
                <web-app><env-entry><env-entry-name>k</env-entry-name>
                <env-entry-value>ab&quoted-text</env-entry-value></env-entry></web-app>"""));

        var trace = new StringWriter();
        refusal.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains("quoted-text"), trace.toString());
        assertTrue(refusal.getMessage().contains("line 2"), refusal.getMessage());
    }
}

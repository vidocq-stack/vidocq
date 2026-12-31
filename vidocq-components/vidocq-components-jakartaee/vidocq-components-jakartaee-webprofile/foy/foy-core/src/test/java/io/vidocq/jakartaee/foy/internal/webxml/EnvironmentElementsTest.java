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
package io.vidocq.jakartaee.foy.internal.webxml;

import io.vidocq.jakartaee.foy.internal.webxml.EnvironmentElement.InjectionTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** The Jakarta EE environment elements, read from the descriptors. */
class EnvironmentElementsTest {

    private static List<EnvironmentElement> read(String body) throws IOException {
        return WebXmlParser.parse(new ByteArrayInputStream(("<web-app version=\"6.1\">" + body + "</web-app>")
                .getBytes(StandardCharsets.UTF_8))).environment();
    }

    @ParameterizedTest
    @CsvSource({
        "env-entry, env-entry-name", "ejb-ref, ejb-ref-name", "ejb-local-ref, ejb-ref-name",
        "service-ref, service-ref-name", "resource-ref, res-ref-name", "resource-env-ref, resource-env-ref-name",
        "message-destination-ref, message-destination-ref-name", "message-destination, message-destination-name",
        "persistence-context-ref, persistence-context-ref-name", "persistence-unit-ref, persistence-unit-ref-name",
        "data-source, name", "mail-session, name", "connection-factory, name", "administered-object, name",
        "jms-connection-factory, name", "jms-destination, name", "context-service, name", "managed-executor, name",
        "managed-scheduled-executor, name", "managed-thread-factory, name"})
    void readsEveryElementByItsName(String element, String nameElement) throws Exception {
        var read = read("<" + element + "><description>d</description><" + nameElement + "> a/b </" + nameElement
                + "></" + element + ">");
        assertEquals(1, read.size(), read::toString);
        assertEquals(element, read.getFirst().element());
        assertEquals("a/b", read.getFirst().name());
    }

    @Test
    void readsTheChildrenOfAReference() throws Exception {
        var ref = read("""
                <resource-ref><res-ref-name>jdbc/orders</res-ref-name><res-type>javax.sql.DataSource</res-type>
                  <lookup-name> java:comp/env/orders </lookup-name></resource-ref>""").getFirst();
        assertEquals(Optional.of("javax.sql.DataSource"), ref.value("res-type"));
        assertEquals(Optional.of("java:comp/env/orders"), ref.value("lookup-name"));
        assertEquals(Optional.empty(), ref.value("res-auth"));
    }

    @Test
    void keepsTheSpacesOfAnEntryValue() throws Exception {
        var entry = read("<env-entry><env-entry-name>s</env-entry-name><env-entry-type> java.lang.String "
                + "</env-entry-type><env-entry-value> a b </env-entry-value></env-entry>").getFirst();
        assertEquals(Optional.of(" a b "), entry.value("env-entry-value"));
        assertEquals(Optional.of("java.lang.String"), entry.value("env-entry-type"));
    }

    @Test
    void readsTheInjectionTargetsApart() throws Exception {
        var entry = read("""
                <env-entry><env-entry-name>s</env-entry-name>
                  <injection-target><injection-target-class>a.B</injection-target-class>
                    <injection-target-name>c</injection-target-name></injection-target></env-entry>""").getFirst();
        assertEquals(List.of(new InjectionTarget("a.B", "c")), entry.injectionTargets());
        assertEquals(Optional.empty(), entry.value("injection-target"));
    }

    @Test
    void readsNestedChildren() throws Exception {
        var source = read("""
                <data-source><name>java:app/db</name>
                  <property><name>k</name><value>v</value></property></data-source>""").getFirst();
        var property = source.children().getLast();
        assertEquals("", property.text());
        assertEquals("v", property.children().getLast().text());
    }

    @Test
    void namesALifecycleCallbackByItsClassAndMethod() throws Exception {
        var read = read("""
                <post-construct><lifecycle-callback-class>a.B</lifecycle-callback-class>
                  <lifecycle-callback-method>init</lifecycle-callback-method></post-construct>
                <pre-destroy><lifecycle-callback-method>stop</lifecycle-callback-method></pre-destroy>""");
        assertEquals(List.of("a.B.init", "stop"), read.stream().map(EnvironmentElement::name).toList());
    }

    @Test
    void readsAPrefixedElement() throws Exception {
        var read = WebXmlParser.parse(new ByteArrayInputStream("""
                <j:web-app xmlns:j="https://jakarta.ee/xml/ns/jakartaee" version="6.1"><j:env-entry>
                <j:env-entry-name>s</j:env-entry-name></j:env-entry></j:web-app>""".getBytes(StandardCharsets.UTF_8)))
                .environment();
        assertEquals("s", read.getFirst().name());
    }

    @Test
    void refusesAnElementWithoutName() {
        var e = assertThrows(IOException.class, () -> read("<resource-ref><res-type>t</res-type></resource-ref>"));
        assertTrue(e.getMessage().contains("<resource-ref> has no <res-ref-name>"), e.getMessage());
    }

    @Test
    void refusesOneNameDeclaredTwiceWithDifferentContents() {
        String first = "<env-entry><env-entry-name>s</env-entry-name><env-entry-value>1</env-entry-value></env-entry>";
        var e = assertThrows(IOException.class, () -> read(first + first.replace(">1<", ">2<")));
        assertTrue(e.getMessage().contains("two different <env-entry> 's'"), e.getMessage());
    }

    @Test
    void readsARepeatedDeclarationOnce() throws Exception {
        String entry = "<env-entry><env-entry-name>s</env-entry-name></env-entry>";
        assertEquals(1, read(entry + entry).size());
    }
}

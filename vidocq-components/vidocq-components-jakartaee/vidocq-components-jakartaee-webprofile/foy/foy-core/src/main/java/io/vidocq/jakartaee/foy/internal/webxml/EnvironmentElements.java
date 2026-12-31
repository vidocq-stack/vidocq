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

import io.vidocq.jakartaee.foy.internal.webxml.EnvironmentElement.Child;
import io.vidocq.jakartaee.foy.internal.webxml.EnvironmentElement.InjectionTarget;
import jakarta.servlet.ServletException;
import org.w3c.dom.Element;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Reads the {@link EnvironmentElement}s of a descriptor, and merges those of the web fragments (§8.2.3). */
final class EnvironmentElements {

    private static final String NAME = "name";
    private static final String EJB_REF_NAME = "ejb-ref-name";
    private static final String INJECTION_TARGET = "injection-target";
    private static final String CALLBACK_METHOD = "lifecycle-callback-method";

    /** The elements read, and the child that names each of them (web-common_6_1.xsd, jakartaee_11.xsd). */
    private static final Map<String, String> NAMED_BY = Map.ofEntries(
            Map.entry("env-entry", "env-entry-name"),
            Map.entry("ejb-ref", EJB_REF_NAME),
            Map.entry("ejb-local-ref", EJB_REF_NAME),
            Map.entry("service-ref", "service-ref-name"),
            Map.entry("resource-ref", "res-ref-name"),
            Map.entry("resource-env-ref", "resource-env-ref-name"),
            Map.entry("message-destination-ref", "message-destination-ref-name"),
            Map.entry("message-destination", "message-destination-name"),
            Map.entry("persistence-context-ref", "persistence-context-ref-name"),
            Map.entry("persistence-unit-ref", "persistence-unit-ref-name"),
            Map.entry("post-construct", CALLBACK_METHOD),
            Map.entry("pre-destroy", CALLBACK_METHOD),
            Map.entry("data-source", NAME),
            Map.entry("mail-session", NAME),
            Map.entry("connection-factory", NAME),
            Map.entry("administered-object", NAME),
            Map.entry("jms-connection-factory", NAME),
            Map.entry("jms-destination", NAME),
            Map.entry("context-service", NAME),
            Map.entry("managed-executor", NAME),
            Map.entry("managed-scheduled-executor", NAME),
            Map.entry("managed-thread-factory", NAME));

    /** The elements collected, by {@link #key}, in declaration order. */
    private final Map<String, EnvironmentElement> elements = new LinkedHashMap<>();

    /**
     * Collects {@code e}, a child of the root of a descriptor, when it is an environment element.
     *
     * @throws IllegalArgumentException when it has no name, or when the descriptor already declares its name with
     *         another content
     */
    void accept(Element e) {
        String element = WebXmlParser.localName(e);
        String namedBy = NAMED_BY.get(element);
        if (namedBy == null) return;
        EnvironmentElement read = parse(e, element, namedBy);
        EnvironmentElement declared = elements.putIfAbsent(key(read), read);
        if (declared != null && !declared.equals(read)) {
            throw new IllegalArgumentException("two different <" + element + "> '" + read.name() + "'");
        }
    }

    /** The elements collected, in declaration order. */
    List<EnvironmentElement> read() {
        return List.copyOf(elements.values());
    }

    private static EnvironmentElement parse(Element e, String element, String namedBy) {
        String name = WebXmlParser.firstText(e, namedBy);
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("a <" + element + "> has no <" + namedBy + ">");
        }
        String callbackClass = WebXmlParser.firstText(e, "lifecycle-callback-class");
        var children = new ArrayList<Child>();
        var targets = new ArrayList<InjectionTarget>();
        for (Element c : WebXmlParser.children(e)) {
            if (WebXmlParser.localName(c).equals(INJECTION_TARGET)) {
                targets.add(new InjectionTarget(WebXmlParser.firstText(c, "injection-target-class"),
                        WebXmlParser.firstText(c, "injection-target-name")));
            } else {
                children.add(child(c));
            }
        }
        return new EnvironmentElement(element, callbackClass == null ? name : callbackClass + "." + name, children,
                targets);
    }

    private static Child child(Element e) {
        String name = WebXmlParser.localName(e);
        List<Child> children = WebXmlParser.children(e).stream().map(EnvironmentElements::child).toList();
        if (!children.isEmpty()) return new Child(name, "", children);
        String text = WebXmlParser.text(e);
        // The spaces of a java.lang.String entry are part of its value.
        return new Child(name, name.equals("env-entry-value") ? e.getTextContent() : text, List.of());
    }

    /**
     * The elements of web.xml, then those only the fragments declare. web.xml wins over a fragment, whose injection
     * targets are still added.
     *
     * @throws ServletException when two fragments declare one name with different contents and web.xml does not
     */
    static List<EnvironmentElement> merge(WebAppDescriptor webXml, List<Fragment> ordered) throws ServletException {
        var merged = new LinkedHashMap<String, EnvironmentElement>();
        for (EnvironmentElement e : webXml.environment()) merged.put(key(e), e);
        var fromFragment = new LinkedHashMap<String, String>();
        for (Fragment f : ordered) {
            for (EnvironmentElement e : f.descriptor().environment()) {
                String key = key(e);
                EnvironmentElement declared = merged.putIfAbsent(key, e);
                if (declared == null) {
                    fromFragment.put(key, f.id());
                    continue;
                }
                String first = fromFragment.get(key);
                if (first != null && !Objects.equals(declared.children(), e.children())) {
                    throw MergeSlots.conflict("<" + e.element() + "> '" + e.name() + "'", first, f.id());
                }
                merged.put(key, withTargetsOf(declared, e));
            }
        }
        return List.copyOf(merged.values());
    }

    private static EnvironmentElement withTargetsOf(EnvironmentElement declared, EnvironmentElement other) {
        var targets = new LinkedHashSet<>(declared.injectionTargets());
        targets.addAll(other.injectionTargets());
        return new EnvironmentElement(declared.element(), declared.name(), declared.children(), List.copyOf(targets));
    }

    private static String key(EnvironmentElement e) {
        return e.element() + ' ' + e.name();
    }
}

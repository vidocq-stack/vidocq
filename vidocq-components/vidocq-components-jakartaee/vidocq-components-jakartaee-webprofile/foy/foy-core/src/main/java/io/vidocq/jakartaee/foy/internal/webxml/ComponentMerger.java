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

import io.vidocq.jakartaee.foy.internal.webxml.MergeSlots.Keyed;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.FilterDef;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.FilterMappingDef;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.MultipartConfigDef;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.ServletDef;
import io.vidocq.jakartaee.foy.internal.webxml.WebAppDescriptor.ServletMappingDef;
import jakarta.servlet.ServletException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The component part of the fragment merge (Servlet 6.1 §8.2.3): servlets, filters, their
 * mappings and listeners. Package-private helper of {@link FragmentMerger}.
 */
final class ComponentMerger {

    private static final String SERVLET = "servlet";

    private ComponentMerger() {}

    /** A servlet or filter being merged; servlet-only fields stay unset for filters. */
    private static final class Component {
        final String kind;
        final String name;
        final boolean inWebXml;
        String className;
        /** web.xml named the class: fragments cannot change it (§8.2.3 rule 1.c otherwise fills it). */
        boolean classFromWebXml;
        String classFragment;
        final Keyed<String> params;
        Boolean async;
        int loadOnStartup = Integer.MIN_VALUE;
        MultipartConfigDef multipart;
        boolean enabled = true;
        String runAs;
        String jspFile;
        final Keyed<String> roleRefs;

        Component(String kind, String name, boolean inWebXml) {
            this.kind = kind;
            this.name = name;
            this.inWebXml = inWebXml;
            this.params = new Keyed<>("<init-param>", " for " + kind + " '" + name + "'");
            this.roleRefs = new Keyed<>("<security-role-ref>", " for " + kind + " '" + name + "'");
        }

        void fromWebXml(String cls, Map<String, String> initParams, Boolean asyncSupported) {
            className = cls;
            classFromWebXml = cls != null;
            params.webXml(initParams);
            async = asyncSupported;
        }

        void fromFragment(String fragmentId, String cls, Map<String, String> initParams, Boolean asyncSupported)
                throws ServletException {
            if (!classFromWebXml && cls != null) {
                if (className == null) {
                    className = cls;
                    classFragment = fragmentId;
                } else if (!className.equals(cls)) {
                    throw MergeSlots.conflict("<" + kind + "-class> for " + kind + " '" + name + "'",
                            classFragment, fragmentId);
                }
            }
            params.fragment(fragmentId, initParams);
            if (async == null) async = asyncSupported;
        }

        /** Takes web.xml's servlet declaration {@code d}. */
        void servletFromWebXml(ServletDef d) {
            fromWebXml(d.className(), d.initParams(), d.asyncSupported());
            loadOnStartup = d.loadOnStartup();
            multipart = d.multipartConfig();
            enabled = d.enabled();
            runAs = d.runAs();
            jspFile = d.jspFile();
            roleRefs.webXml(d.securityRoleRefs());
        }

        /** Merges the servlet declaration {@code d} of the fragment {@code fragmentId}. */
        void servletFromFragment(String fragmentId, ServletDef d) throws ServletException {
            fromFragment(fragmentId, d.className(), d.initParams(), d.asyncSupported());
            if (loadOnStartup == Integer.MIN_VALUE) loadOnStartup = d.loadOnStartup();
            if (multipart == null) multipart = d.multipartConfig();
            if (runAs == null) runAs = d.runAs();
            if (jspFile == null) jspFile = d.jspFile();
            // web.xml wins per role-name; fragments add the others, and two fragments that disagree on a
            // role-name fail the deployment (§8.2.3).
            roleRefs.fragment(fragmentId, d.securityRoleRefs());
            // web.xml decides <enabled>; between fragments, one "false" disables the servlet.
            // Approximation: the parser keeps <enabled> as a plain boolean (absent = true), so an
            // explicit <enabled>true</enabled> in a fragment cannot override another's false.
            if (!inWebXml) enabled &= d.enabled();
        }

        Map<String, String> initParams() {
            return Collections.unmodifiableMap(new LinkedHashMap<>(params.values()));
        }
    }

    static List<ServletDef> servlets(WebAppDescriptor webXml, List<Fragment> ordered) throws ServletException {
        Map<String, Component> byName = new LinkedHashMap<>();
        for (ServletDef d : webXml.servlets()) {
            byName.computeIfAbsent(d.name(), n -> new Component(SERVLET, n, true)).servletFromWebXml(d);
        }
        for (Fragment f : ordered) {
            for (ServletDef d : f.descriptor().servlets()) {
                byName.computeIfAbsent(d.name(), n -> new Component(SERVLET, n, false)).servletFromFragment(f.id(), d);
            }
        }
        var out = new ArrayList<ServletDef>();
        for (Component c : byName.values()) {
            out.add(new ServletDef(c.name, c.className, c.initParams(), c.async, c.loadOnStartup,
                    c.multipart, c.enabled, c.runAs, c.jspFile, new LinkedHashMap<>(c.roleRefs.values())));
        }
        return out;
    }

    static List<FilterDef> filters(WebAppDescriptor webXml, List<Fragment> ordered) throws ServletException {
        Map<String, Component> byName = new LinkedHashMap<>();
        for (FilterDef d : webXml.filters()) {
            byName.computeIfAbsent(d.name(), n -> new Component("filter", n, true))
                    .fromWebXml(d.className(), d.initParams(), d.asyncSupported());
        }
        for (Fragment f : ordered) {
            for (FilterDef d : f.descriptor().filters()) {
                byName.computeIfAbsent(d.name(), n -> new Component("filter", n, false))
                        .fromFragment(f.id(), d.className(), d.initParams(), d.asyncSupported());
            }
        }
        var out = new ArrayList<FilterDef>();
        for (Component c : byName.values()) out.add(new FilterDef(c.name, c.className, c.initParams(), c.async));
        return out;
    }

    /**
     * §8.2.3 rule 1.d: web.xml's mappings of a servlet replace the fragments' ones; otherwise the
     * union. One pattern on two servlets fails the deployment (§12.2), whether one descriptor maps both
     * (BUG-20261211-24) or two do; a fragment's mapping already declared for the same servlet is kept once.
     */
    static List<ServletMappingDef> servletMappings(WebAppDescriptor webXml, List<Fragment> ordered)
            throws ServletException {
        var out = new ArrayList<>(webXml.servletMappings());
        Set<String> mappedInXml = new HashSet<>();
        Map<String, String> servletOf = new HashMap<>();
        Map<String, String> fragmentOf = new HashMap<>(); // absent: declared by web.xml
        for (ServletMappingDef m : webXml.servletMappings()) {
            mappedInXml.add(m.servletName());
            String owner = servletOf.putIfAbsent(m.urlPattern(), m.servletName());
            if (owner != null && !owner.equals(m.servletName())) throw sharedPattern(m, owner, "web.xml");
        }
        for (Fragment f : ordered) {
            for (ServletMappingDef m : f.descriptor().servletMappings()) {
                if (mappedInXml.contains(m.servletName())) continue;
                String owner = servletOf.get(m.urlPattern());
                if (owner == null) {
                    servletOf.put(m.urlPattern(), m.servletName());
                    fragmentOf.put(m.urlPattern(), f.id());
                    out.add(m);
                } else if (!owner.equals(m.servletName())) {
                    throw sharedPattern(m, owner, fragmentOf.get(m.urlPattern()), f.id());
                }
            }
        }
        return out;
    }

    /**
     * §12.2: the failure of the fragment {@code fragment} mapping the pattern of {@code second}, which the servlet
     * {@code first} holds since the fragment {@code firstFragment}, or web.xml ({@code null}).
     */
    private static ServletException sharedPattern(ServletMappingDef second, String first, String firstFragment,
                                                  String fragment) {
        if (firstFragment == null) {
            return new ServletException("conflicting <servlet-mapping> for url-pattern '" + second.urlPattern()
                    + "': servlet '" + first + "' in web.xml and servlet '" + second.servletName()
                    + "' in web fragment " + fragment);
        }
        if (firstFragment.equals(fragment)) return sharedPattern(second, first, "web fragment " + fragment);
        return MergeSlots.conflict("<servlet-mapping> for url-pattern '" + second.urlPattern()
                + "' (servlets '" + first + "' and '" + second.servletName() + "')", firstFragment, fragment);
    }

    /** The failure of one descriptor that maps the pattern of {@code second} to the servlet {@code first} too. */
    private static ServletException sharedPattern(ServletMappingDef second, String first, String descriptor) {
        return new ServletException("conflicting <servlet-mapping> for url-pattern '" + second.urlPattern()
                + "': servlets '" + first + "' and '" + second.servletName() + "' in " + descriptor);
    }

    /** web.xml mappings first, then the fragments' in merge order; web.xml's mappings of a filter replace the fragments' ones. */
    static List<FilterMappingDef> filterMappings(WebAppDescriptor webXml, List<Fragment> ordered) {
        var out = new ArrayList<>(webXml.filterMappings());
        var seen = new HashSet<>(out);
        Set<String> mappedInXml = new HashSet<>();
        for (FilterMappingDef m : webXml.filterMappings()) mappedInXml.add(m.filterName());
        for (Fragment f : ordered) {
            for (FilterMappingDef m : f.descriptor().filterMappings()) {
                // An identical mapping declared again by a later fragment is kept once.
                if (!mappedInXml.contains(m.filterName()) && seen.add(m)) out.add(m);
            }
        }
        return out;
    }

    static List<String> listeners(WebAppDescriptor webXml, List<Fragment> ordered) {
        var out = new LinkedHashSet<>(webXml.listenerClasses());
        for (Fragment f : ordered) out.addAll(f.descriptor().listenerClasses());
        return List.copyOf(out);
    }
}

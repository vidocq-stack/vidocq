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

import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.jakartaee.vauban.naming.JavaNaming;
import io.vidocq.jakartaee.vauban.resources.ResourceUnbound;

import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The JNDI {@code java:} namespace (vidocq#297): bricks and applications that look a resource up with
 * {@code new InitialContext().lookup("java:comp/env/jdbc/orders")}, as on an application server, get the
 * bean {@code vidocq.properties} binds that name to.
 *
 * <p>Vauban Naming does the work; this extension makes its factory the JVM default in {@link #configure},
 * before the first {@code InitialContext} of the application, unless the application chose a factory, and
 * removes it in {@link #onStop}. The contexts hold no container, so they follow a {@code vidocq:dev} restart.
 *
 * <p>The names are declared with {@code vidocq.naming.<name without "java:"> = <target>}: a target starting with
 * {@code java:} links to that name, any other target is a bean written as text, such as
 * {@code javax.sql.DataSource @Named("orders")} (Vauban's {@code JndiTarget.bean(String, ClassLoader)}).
 *
 * <p>With Foy, the environment elements of {@code web.xml} and of the web fragments declare names too
 * ({@link DescriptorNames}): Foy reads them and binds none.
 */
public final class NamingExtension implements VidocqExtension, StartupReportContributor {

    private static final String JAVA_NAMES = "java: names";
    private static final String PREFIX = "vidocq.naming.";
    private static final Set<String> NAMESPACES = Set.of("comp/", "module/", "app/", "global/");

    private volatile boolean installed;
    private volatile String kept;
    /** The names of the configuration and those the build links, for the report. */
    private final AtomicReference<Map<String, String>> declared = new AtomicReference<>(Map.of());
    /** What the web descriptors of the application declare. */
    private final AtomicReference<DescriptorEnvironment> descriptors =
            new AtomicReference<>(DescriptorEnvironment.EMPTY);
    /** The references of the descriptors a lookup does not answer, to the reason. */
    private final AtomicReference<Map<DescriptorEnvironment.Reference, String>> unanswered =
            new AtomicReference<>(Map.of());

    @Override public String name() { return "naming"; }
    @Override public String id() { return "naming"; }
    @Override public String title() { return "Naming (JNDI)"; }

    @Override
    public Set<String> configKeys() {
        return Set.of(PREFIX + "*", ResourceUnbound.PROPERTY);
    }

    /**
     * The names {@code config} declares: {@code "java:" + key without vidocq.naming.} to the trimmed target, sorted.
     *
     * @throws IllegalStateException for a key under {@code vidocq.naming.} outside the four namespaces, such as
     *                               {@code vidocq.naming.comp.env.toto}
     */
    static Map<String, String> declarations(VidocqConfig config) {
        Map<String, String> names = new TreeMap<>();
        if (config == null) {
            return names;
        }
        for (String key : config.getPropertyNames()) {
            if (!key.startsWith(PREFIX)) {
                continue;
            }
            String name = key.substring(PREFIX.length());
            if (NAMESPACES.stream().noneMatch(name::startsWith) || name.endsWith("/")) {
                throw new IllegalStateException("Unknown naming key " + key + ": a name starts with comp/, module/, "
                        + "app/ or global/, such as vidocq.naming.comp/env/jdbc/orders for java:comp/env/jdbc/orders");
            }
            config.getValue(key).ifPresent(target -> names.put("java:" + name, target.strip()));
        }
        return names;
    }

    @Override
    public void configure(VidocqConfig config) {
        ClassLoader application = Thread.currentThread().getContextClassLoader();
        descriptors.set(readsDescriptors(application) ? DescriptorReader.read(application)
                : DescriptorEnvironment.EMPTY);
        DescriptorNames.declare(descriptors.get());
        Map<String, String> configured = declarations(config);
        ConfiguredNames.declare(configured);
        // The <data-source>s of the descriptors are pools, as the data sources the build found: the same links.
        Map<String, String> pools = new TreeMap<>(descriptors.get().pools());
        pools.putAll(BuiltLinks.read(application));
        Map<String, String> built = BuiltLinks.under(pools, configured, descriptors.get());
        BuiltLinks.declare(built);
        Map<String, String> reported = new TreeMap<>(built);
        reported.putAll(configured);
        declared.set(reported);
        // What an unbound @Resource name does: fail (the default) or inject null. Read where the application
        // runs, never at build; an unknown value refuses the boot with its message.
        if (config != null) {
            config.getValue(ResourceUnbound.PROPERTY).ifPresent(ResourceUnbound::publish);
        }
        installed = JavaNaming.installAsDefault(application);
        if (!installed) {
            String property = System.getProperty(Context.INITIAL_CONTEXT_FACTORY);
            kept = property != null ? property : "set in jndi.properties";
        }
    }

    /** Whether the application has Foy, which reads its web descriptors; without it, nothing deploys them. */
    private static boolean readsDescriptors(ClassLoader application) {
        if (application == null) {
            return false;
        }
        Module module = NamingExtension.class.getModule();
        if (module.isNamed()) {
            // `requires static`: read when the application resolves it
            return module.getLayer().findModule("io.vidocq.jakartaee.foy.core").filter(module::canRead).isPresent();
        }
        return NamingExtension.class.getClassLoader()
                .getResource("io/vidocq/jakartaee/foy/internal/boot/ApplicationSources.class") != null;
    }

    /**
     * Looks every reference of the descriptors up once the container runs, for the report: one that nothing answers
     * does not stop the application, whose code may never look it up. Not under a factory the application chose,
     * which answers for itself.
     */
    @SuppressWarnings("BanJNDI") // the names the application itself declares, never user input
    @Override
    public void onStart(ExtensionContext context) {
        if (!installed) {
            return;
        }
        Map<DescriptorEnvironment.Reference, String> failed = new LinkedHashMap<>();
        for (DescriptorEnvironment.Reference reference : descriptors.get().references()) {
            try {
                new InitialContext().lookup(reference.name());
            } catch (NamingException | RuntimeException e) {
                failed.put(reference, e.getMessage());
            }
        }
        unanswered.set(failed);
    }

    @Override
    public void onStop() {
        if (installed) {
            JavaNaming.uninstall();
            installed = false;
        }
        kept = null;
        declared.set(Map.of());
        ConfiguredNames.declare(Map.of());
        BuiltLinks.declare(Map.of());
        descriptors.set(DescriptorEnvironment.EMPTY);
        DescriptorNames.declare(DescriptorEnvironment.EMPTY);
        unanswered.set(Map.of());
        ResourceUnbound.reset();
    }

    private static String advice(DescriptorEnvironment.Reference reference) {
        return reference.element().equals(DescriptorEnvironment.DATA_SOURCE)
                ? "Depend on vidocq-runtime-mansart-pool-webxml-extension, which opens its pool, and add"
                        + " vidocq-runtime-mansart-pool-datasources-codegen to the annotationProcessorPaths, which"
                        + " generates its bean; or remove the element"
                : "Declare vidocq.naming." + reference.name().substring("java:".length()) + " in vidocq.properties, as"
                        + " a bean or as a link to another name, or remove the element";
    }

    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        section.summary("JNDI java: namespace");
        if (installed) {
            section.row(JAVA_NAMES, "the declared names, from the CDI container");
        } else if (kept != null) {
            section.row(JAVA_NAMES, "the application's factory, " + kept);
        } else {
            section.row(JAVA_NAMES, "not initialized");
        }
        declared.get().forEach(section::row);
        // The type of an entry, never its value: it may be a password.
        descriptors.get().values().forEach((name, value) -> section.row(name,
                "<env-entry>, " + (value instanceof Enum<?> constant ? constant.getDeclaringClass() : value.getClass())
                        .getName()));
        descriptors.get().links().forEach(section::row);
        unanswered.get().forEach((reference, reason) -> section.anomaly("NAMING-001",
                "The web descriptors declare <" + reference.element() + "> " + reference.name()
                        + ", but its lookup fails: " + reason,
                advice(reference)));
        for (DescriptorEnvironment.Reference callback : descriptors.get().callbacks()) {
            section.anomaly("NAMING-002", "The <" + callback.element() + "> method " + callback.name()
                    + " of the web descriptors is never called",
                    "Annotate it with @PostConstruct or @PreDestroy, and remove the element");
        }
    }
}

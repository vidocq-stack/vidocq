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
package io.vidocq.jakartaee.foy.tests.architecture;

import java.util.Map;

import io.vidocq.archrules.Jdk;
import io.vidocq.archrules.Layer;
import io.vidocq.archrules.Packages;
import io.vidocq.archrules.PlatformThreads;
import io.vidocq.archrules.VidocqArchRules;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;

/**
 * Foy's own rules, which no scanner knows, as ArchUnit rules (Vidocq/vidocq#289). They come from the shared
 * {@code vidocq-archrules} library of {@code vidocq-parent}, set to Foy's packages; each names the document it
 * comes from. A rule holds for whatever classes it is given: {@link ArchitectureRulesTest} gives it the shipped
 * classes, {@link ArchitectureRulesSelfTest} fixtures that break it.
 *
 * <p>The root package of each shipped module: {@code io.vidocq.jakartaee.foy.spi} (foy-api), {@code io.vidocq.jakartaee.foy.processor}
 * (foy-processor), {@code io.vidocq.jakartaee.foy.internal} (foy-core), {@code io.vidocq.jakartaee.foy.cdi.vauban} (foy-cdi-vauban)
 * {@code io.vidocq.jakartaee.foy.chappe} (foy-chappe) and {@code io.vidocq.jakartaee.foy.websocket} (foy-websocket).
 */
final class ArchitectureRules {

    private static final String README_MODULES = "README, Modules";

    /**
     * README, Modules: foy-api holds the SPI interfaces, with no dependency beyond the Servlet API. Its module
     * descriptor also reads the annotation and CDI APIs, statically; {@code jakarta.inject} is part of the latter.
     */
    static final ArchRule API_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.spi.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.servlet..",
                    "jakarta.annotation..",
                    "jakarta.enterprise..",
                    "jakarta.inject..",
                    "io.vidocq.jakartaee.foy.spi.."),
            README_MODULES + "; module-info.java of foy-api");

    /**
     * README, Modules: foy-processor is a build-time tool with zero dependency, {@code java.compiler} only, never
     * shipped in the application.
     */
    static final ArchRule PROCESSOR_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.processor.."},
            Packages.of(Jdk.COMPILER, "io.vidocq.jakartaee.foy.processor.."),
            README_MODULES);

    /**
     * Workspace AGENTS.md, "Zero external dependency for what ships", and the module descriptor of foy-core: the
     * Servlet API, the CDI and annotation APIs read statically, foy-api, and chappe-api, the contract of the HTTP
     * transport (README, "Transport"). Never chappe-websocket, which brings Chappe's engine (foy-chappe uses it),
     * never that engine, never Vauban.
     */
    static final ArchRule CORE_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.internal.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.servlet..",
                    "jakarta.annotation..",
                    "jakarta.enterprise..",
                    "io.vidocq.transport.chappe.api..",
                    "io.vidocq.jakartaee.foy.spi..",
                    "io.vidocq.jakartaee.foy.internal.."),
            "workspace AGENTS.md, zero external dependency; module-info.java of foy-core");

    /**
     * README, Modules: foy-cdi-vauban is the bridge to Vauban, the one module that uses it. Its module descriptor
     * reads foy-api, the CDI API, vauban-api, vauban-core and vauban-webcontexts, not foy-core. internals.adoc,
     * Servlet built-in beans: the provider and the client proxies vauban-processor generates for those beans name
     * vauban-api's types. internals.adoc, Sessions across a redeploy: vauban-api's {@code Passivation} binds the
     * container that a session import reads the CDI state back into.
     */
    static final ArchRule CDI_VAUBAN_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.cdi.vauban.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.servlet..",
                    "jakarta.enterprise..",
                    "jakarta.inject..",
                    "io.vidocq.jakartaee.vauban.api..",
                    "io.vidocq.jakartaee.vauban.core..",
                    "io.vidocq.jakartaee.vauban.webcontexts..",
                    "io.vidocq.jakartaee.foy.spi..",
                    "io.vidocq.jakartaee.foy.cdi.vauban.."),
            README_MODULES + "; internals.adoc, Servlet built-in beans and Sessions across a redeploy;"
                    + " module-info.java of foy-cdi-vauban");

    /**
     * README, Modules: foy-chappe is the Chappe adapter. Its module descriptor reads foy-core,
     * chappe-api and chappe-websocket; it never names Chappe's engine (chappe-core, chappe-http).
     */
    static final ArchRule CHAPPE_ADAPTER_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.chappe.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.servlet..",
                    "jakarta.enterprise..",
                    "io.vidocq.transport.chappe.api..",
                    "io.vidocq.transport.chappe.websocket..",
                    "io.vidocq.jakartaee.foy.spi..",
                    "io.vidocq.jakartaee.foy.internal..",
                    "io.vidocq.jakartaee.foy.chappe.."),
            README_MODULES + "; module-info.java of foy-chappe");

    /**
     * WEBSOCKET.md and the module descriptor of foy-websocket: the Servlet and WebSocket APIs and foy-api's SPI.
     * Never foy-core, never Chappe (the transport takeover goes through {@code io.vidocq.jakartaee.foy.spi.websocket}).
     */
    static final ArchRule WEBSOCKET_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.websocket.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.servlet..",
                    "jakarta.websocket..",
                    "io.vidocq.jakartaee.foy.spi..",
                    "io.vidocq.jakartaee.foy.websocket.."),
            "WEBSOCKET.md; module-info.java of foy-websocket");

    /**
     * WEBSOCKET.md, CDI, and the module descriptor of foy-websocket-cdi: the extension that makes the endpoints beans
     * runs in any CDI container, at the build of the applications too.
     */
    static final ArchRule WEBSOCKET_CDI_DEPENDENCIES = VidocqArchRules.dependOnlyOn(
            new String[] {"io.vidocq.jakartaee.foy.cdi.websocket.."},
            Packages.of(
                    Jdk.RUNTIME,
                    "jakarta.websocket..",
                    "jakarta.enterprise..",
                    "io.vidocq.jakartaee.foy.spi..",
                    "io.vidocq.jakartaee.foy.cdi.websocket.."),
            "WEBSOCKET.md; module-info.java of foy-websocket-cdi");

    /**
     * README, Modules, and the module descriptors: foy-api is the bottom layer and reads no other Foy module;
     * foy-core builds on it; foy-cdi-vauban builds on foy-api alone, foy-chappe on foy-core; nothing builds on
     * the last two. foy-processor stands alone, a build-time tool.
     */
    static final ArchRule LAYERS = VidocqArchRules.layers(
            README_MODULES + "; the module-info.java files",
            Layer.named("API").in("io.vidocq.jakartaee.foy.spi..").accessesNoLayer(),
            Layer.named("Processor").in("io.vidocq.jakartaee.foy.processor..").accessesNoLayer().accessibleByNone(),
            Layer.named("Core").in("io.vidocq.jakartaee.foy.internal..").accessibleOnlyBy("Chappe adapter"),
            Layer.named("CDI Vauban").in("io.vidocq.jakartaee.foy.cdi.vauban..").accessibleByNone(),
            Layer.named("Chappe adapter").in("io.vidocq.jakartaee.foy.chappe..").accessibleByNone(),
            Layer.named("WebSocket").in("io.vidocq.jakartaee.foy.websocket..").accessibleByNone(),
            Layer.named("WebSocket CDI").in("io.vidocq.jakartaee.foy.cdi.websocket..").accessibleByNone());

    /**
     * internals.adoc, Component resolution: the documented reflective fallbacks, each with its reason. The same
     * list as {@code NoProductReflectionTest} in foy-core, plus the class of foy-cdi-vauban that page names, and
     * {@code SerialShape}, whose lookups match none of that test's patterns: it looks up the declared
     * {@code serialVersionUID} field and {@code writeObject} method of a class on both sides of a session swap, as
     * {@code ObjectStreamClass} already does for its descriptor (BUG-20261117-01), and
     * {@code LoadedServletSecurity}, whose {@code getDeclaredAnnotation} they do not match either
     * (BUG-20261203-07). Nested classes share the entry of their top-level class.
     */
    static final Map<String, String> REFLECTIVE_FALLBACKS = Map.of(
            "io.vidocq.jakartaee.foy.internal.gen.LoadedServletSecurity",
            "the @ServletSecurity of a class whose bytes cannot be read, or may be newer than the loaded class (a"
                    + " directory dev mode compiles in place), so that its constraint is never dropped",
            "io.vidocq.jakartaee.foy.internal.gen.WebComponentRegistry",
            "the registry tiers: a class loaded by name, the generated companion, the last and logged reflective tier",
            "io.vidocq.jakartaee.foy.internal.boot.ComponentFactory",
            "its Reflective factory, used only on explicit opt-out and in tests",
            "io.vidocq.jakartaee.foy.internal.gen.IndexedHandlesTypesResolver",
            "loads the entries of META-INF/foy/class-index.list by name, without initialising them",
            "io.vidocq.jakartaee.foy.cdi.vauban.CdiWebComponentsCreator",
            "loads the class names recorded at build time, as a synthetic bean parameter cannot carry a Class",
            "io.vidocq.jakartaee.foy.internal.session.SessionExport",
            "deserializes session attributes through the new application layer's loader, by the class names the "
                    + "stream carries",
            "io.vidocq.jakartaee.foy.internal.session.SerialShape",
            "at a session export and import, whether an application class as loaded declares serialVersionUID or "
                    + "writeObject: the class file its loader serves need not be the bytes it defined, as a dev swap "
                    + "compiles in place");

    /**
     * Workspace AGENTS.md, "Maximum static code generation", and internals.adoc: reflection remains only as the
     * documented fallbacks above.
     */
    static final ArchRule NO_REFLECTION = VidocqArchRules.noReflection(
            REFLECTIVE_FALLBACKS, "workspace AGENTS.md, static code generation; internals.adoc, Component resolution");

    /**
     * Workspace AGENTS.md, "Virtual Threads everywhere for I/O": no platform-thread pool without a documented
     * reason. Foy runs each request, async task and I/O callback on a virtual thread (concepts.adoc). An executor
     * given a virtual-thread factory, as the session reaper is, keeps the rule.
     */
    static final ArchRule NO_PLATFORM_THREADS = VidocqArchRules.noPlatformThreads(
            PlatformThreads.UNLESS_THREAD_FACTORY_GIVEN, "workspace AGENTS.md, Virtual Threads; concepts.adoc");

    /**
     * migration.adoc and usage.adoc: servlet code runs on a Foy virtual thread, not on Chappe's connection
     * thread, and async work on further virtual threads, so a value kept in a ThreadLocal is not seen where the
     * request continues; each virtual thread also has thread-locals of its own, so a ThreadLocal caches nothing.
     */
    static final ArchRule NO_THREAD_LOCAL = VidocqArchRules.noThreadLocal(
            "a request moves across virtual threads, so a ThreadLocal neither follows it nor caches anything",
            "migration.adoc; usage.adoc");

    /**
     * Foy's AGENTS.md, "Locks": {@code synchronized} is allowed for short blocks without I/O or application code, never
     * on an object the application can reach. The application receives the very object of every class that implements
     * a Servlet or WebSocket API type (the session, the {@code AsyncContext}, the {@code ServletContext}, the request),
     * and a CDI container takes {@code synchronized (session)} around the creation of a session-scoped bean: a monitor
     * the container took on {@code this} is then the application's, and its own work waits for the application's code.
     * Such a class keeps its state under a private object.
     */
    static final ArchRule NO_MONITOR_ON_AN_APPLICATION_OBJECT = ArchRuleDefinition.classes()
            .that()
            .areAssignableTo(JavaClass.Predicates.resideInAnyPackage("jakarta.servlet..", "jakarta.websocket.."))
            .and()
            .resideOutsideOfPackage("jakarta..")
            .should(new TakesNoMonitorOnItself())
            .because("an application holds the very object of a Servlet or WebSocket API type, and a CDI container locks"
                    + " the session around the creation of its beans; Foy's AGENTS.md, Locks");

    private ArchitectureRules() {
        // Rules only.
    }
}

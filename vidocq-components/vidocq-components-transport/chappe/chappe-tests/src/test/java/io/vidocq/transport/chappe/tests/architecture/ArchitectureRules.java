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
package io.vidocq.transport.chappe.tests.architecture;

import java.util.Map;

import io.vidocq.archrules.Layer;
import io.vidocq.archrules.PlatformThreads;
import io.vidocq.archrules.VidocqArchRules;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;

/**
 * Chappe's own rules, which no scanner knows, as ArchUnit rules (Vidocq/vidocq#289). They come from the shared
 * {@code vidocq-archrules} library of {@code vidocq-parent}, set to Chappe's packages; each names the document it
 * comes from. A rule holds for whatever classes it is given: {@link ArchitectureRulesTest} gives it the shipped
 * classes, {@link ArchitectureRulesSelfTest} fixtures that break it.
 */
final class ArchitectureRules {

    /** CLAUDE.md, "Zero dependency": nothing outside the JDK in what Chappe ships. */
    static final ArchRule JDK_ONLY = VidocqArchRules.dependOnlyOn(
            new String[0],
            new String[] {"java..", "javax..", "io.vidocq.transport.chappe.."},
            "CLAUDE.md, Zero dependency");

    /**
     * Workspace CLAUDE.md, "Static code generation": what would be reflection at run time is generated at build
     * time. Chappe has no documented reflective fallback.
     */
    static final ArchRule NO_REFLECTION =
            VidocqArchRules.noReflection(Map.of(), "workspace CLAUDE.md, static code generation");

    /**
     * CLAUDE.md, Standards: "All code uses virtual threads, never use a classic thread pool". A platform thread
     * created one by one breaks the same rule.
     */
    static final ArchRule NO_PLATFORM_THREADS =
            VidocqArchRules.noPlatformThreads(PlatformThreads.NONE, "CLAUDE.md, Standards");

    /**
     * CHAPPE-037 (BUG.md): each virtual thread has thread-locals of its own, so a cache kept in a ThreadLocal is
     * never shared; the buffer pool kept that way served no second connection.
     */
    static final ArchRule NO_THREAD_LOCAL =
            VidocqArchRules.noThreadLocal("a ThreadLocal caches nothing across virtual threads", "BUG.md, CHAPPE-037");

    /**
     * CLAUDE.md, Modules, and the split of #685: chappe-api is the agnostic contract, chappe-http the transport on it,
     * chappe-core runs the server on both. Each protocol is a module of its own on the contract and the transport
     * (chappe-websocket, chappe-grpc), plugged into a router through {@code Router.Builder#add(Routes)} and run by
     * the transport through the takeover interfaces of chappe-http: neither the contract nor the transport knows a
     * protocol, and no protocol knows another. chappe-files is a plain handler on the contract. chappe-grpc-client is
     * a client on the transport and on the types of chappe-grpc ({@code GrpcStatus}); nothing of Chappe depends on
     * it.
     */
    static final ArchRule LAYERS = VidocqArchRules.layers(
            "CLAUDE.md, Modules",
            Layer.named("API").in("io.vidocq.transport.chappe.api..").accessesNoLayer(),
            Layer.named("HTTP")
                    .in("io.vidocq.transport.chappe.http..")
                    .accessibleOnlyBy("Core", "GrpcClient", "Grpc", "WebSocket"),
            Layer.named("Core").in("io.vidocq.transport.chappe.core..").accessibleByNone(),
            Layer.named("WebSocket")
                    .in("io.vidocq.transport.chappe.websocket..")
                    .accessibleByNone(),
            Layer.named("Grpc")
                    .in("io.vidocq.transport.chappe.grpc", "io.vidocq.transport.chappe.grpc.internal..")
                    .accessibleOnlyBy("GrpcClient"),
            Layer.named("Files").in("io.vidocq.transport.chappe.files..").accessibleByNone(),
            Layer.named("GrpcClient")
                    .in("io.vidocq.transport.chappe.grpc.client..")
                    .accessibleByNone());

    /**
     * #685: the contract names no protocol. A type of gRPC, WebSocket or static files in chappe-api would be frozen in
     * the agnostic API of 1.x, and every plain HTTP user would read it there.
     */
    static final ArchRule NO_PROTOCOL_TYPE_IN_THE_CONTRACT = ArchRuleDefinition.noClasses()
            .that()
            .resideInAPackage("io.vidocq.transport.chappe.api..")
            .should()
            .haveSimpleNameStartingWith("Grpc")
            .orShould()
            .haveSimpleNameStartingWith("WebSocket")
            .orShould()
            .haveSimpleNameStartingWith("StaticFile")
            .orShould()
            .haveSimpleName("CloseCodes")
            .because("#685: the protocols are modules of their own, plugged in through Router.Builder#add(Routes)");

    private ArchitectureRules() {}
}

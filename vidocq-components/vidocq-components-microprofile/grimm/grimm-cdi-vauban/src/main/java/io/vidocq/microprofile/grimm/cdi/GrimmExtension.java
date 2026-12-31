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
package io.vidocq.microprofile.grimm.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.ws.rs.Path;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MicroProfile OpenAPI 4.2 integration as a CDI 4.1
 * {@link BuildCompatibleExtension Build-Compatible Extension}.
 *
 * <p>During the {@code @Enhancement} phase, every class annotated with
 * {@link Path @Path} (typically JAX-RS resource beans) is recorded by its fully-qualified
 * name. The collected set reaches the runtime side as the synthetic {@link ScannedTypes} bean,
 * which the {@link GrimmModelCache} feeds to the annotation scanner at startup.</p>
 *
 * <p>The BCE itself performs no scanning — it merely tells CDI which classes are
 * candidates. The actual model build pipeline (spec "Processing rules" — reader → static
 * file → annotation scan → merge → config-apply → filter) runs inside
 * {@link io.vidocq.microprofile.grimm.internal.ModelBuilder} when the model cache is instantiated.</p>
 *
 * <p>The recorded names belong to this extension instance, so to one container: the
 * {@code @Synthesis} phase hands them to a synthetic {@link ScannedTypes} bean, which
 * {@link ScannedTypesCreator} resolves in the container. They used to live in a static set,
 * shared by every container of the class loader (grimm#22).</p>
 *
 * <p>Registered as a Java Modules service in {@code module-info.java}:
 * {@code provides jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension
 * with io.vidocq.microprofile.grimm.cdi.GrimmExtension;}</p>
 */
public final class GrimmExtension implements BuildCompatibleExtension {

    /** Grimm's own classes stay out of the document: /openapi must not list itself (spec §2.2). */
    static final String OWN_PACKAGE_PREFIX = "io.vidocq.microprofile.grimm.";

    /**
     * The packages of the bricks whose endpoints the runtime serves beside the application (health, metrics, the
     * token endpoints…): they are not the application's API, so they stay out of its document, as in the other
     * MicroProfile runtimes (BUG-20261030-03). The runtime's examples, in {@code io.vidocq.runtime.examples}, are
     * applications and stay in.
     */
    private static final java.util.List<String> RUNTIME_PREFIXES = java.util.List.of(OWN_PACKAGE_PREFIX,
            "io.vidocq.microprofile.knock.", "io.vidocq.microprofile.dirac.", "io.vidocq.microprofile.humboldt.", "io.vidocq.microprofile.cervantes.",
            "io.vidocq.microprofile.heisenberg.", "io.vidocq.microprofile.ravel.", "io.vidocq.microprofile.cyrano.", "io.vidocq.jakartaee.cassini.",
            "io.vidocq.runtime.extensions.", "io.vidocq.runtime.devconsole.", "io.vidocq.runtime.core.");

    /** Whether the class {@code name} belongs in the application's document: not the runtime's own endpoints. */
    static boolean documented(String name) {
        for (String prefix : RUNTIME_PREFIXES) {
            if (name.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    // One extension instance per container start: the classes of this deployment only, in discovery order. A lock
    // guards them, not a monitor: the project rules forbid `synchronized` (BUG-20261123-50).
    private final ReentrantLock lock = new ReentrantLock();
    private final Set<String> discoveredNames = new LinkedHashSet<>();

    /**
     * Records every application class found by the CDI scanner — spec §4.4: the
     * annotation scan covers <em>all application classes</em>, so {@code @Schema}
     * POJOs and the {@code @OpenAPIDefinition} {@code Application} subclass
     * contribute to the model, not only {@link Path @Path} resources. Grimm's
     * own classes are skipped: the /openapi endpoint itself must not be listed
     * in the document it serves (spec §2.2).
     */
    @Enhancement(types = Object.class, withSubtypes = true)
    public void registerApplicationClass(ClassConfig classConfig) {
        String name = classConfig.info().name();
        if (documented(name)) {
            lock.lock();
            try {
                discoveredNames.add(name);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Hands this container's classes to the runtime, as a synthetic {@link ScannedTypes} bean
     * whose parameter lists their names.
     */
    @Synthesis
    public void registerScannedTypes(SyntheticComponents components) {
        String[] names;
        lock.lock();
        try {
            names = discoveredNames.toArray(String[]::new);
        } finally {
            lock.unlock();
        }
        components.addBean(ScannedTypes.class)
                .type(ScannedTypes.class)
                .scope(Dependent.class)
                .withParam(ScannedTypesCreator.CLASSES, names)
                .createWith(ScannedTypesCreator.class);
    }
}

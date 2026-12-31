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

import io.vidocq.microprofile.grimm.internal.ModelBuilder;
import io.vidocq.microprofile.grimm.internal.config.GrimmConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.openapi.models.OpenAPI;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Holds the assembled {@link OpenAPI} document for the lifetime of the application.
 *
 * <p>Spec §2.1: the {@code /openapi} endpoint must serve a document that is consistent
 * across requests. The cache is populated once, by the first {@link #getDocument()} or an explicit
 * {@link #initialize(GrimmConfig, Collection)}, and then served read-only. Nothing is built before: a runtime that
 * mounts the REST resources itself says where with {@link #servedUnder(Supplier)} first.</p>
 *
 * <p>Thread-safe via {@link ReentrantLock} (no {@code synchronized} — virtual-thread friendly).</p>
 */
@ApplicationScoped
public class GrimmModelCache {

    private final ReentrantLock lock = new ReentrantLock();
    private final ModelBuilder modelBuilder = new ModelBuilder();
    private final AtomicReference<OpenAPI> document = new AtomicReference<>();
    private final GrimmConfig config;
    private final ScannedTypes scannedTypes;
    private final AtomicReference<Supplier<Optional<String>>> servedUnder = new AtomicReference<>(Optional::empty);

    /** CDI constructor. */
    @Inject
    public GrimmModelCache(GrimmConfig config, Instance<ScannedTypes> scannedTypes) {
        // An Instance: ScannedTypes is a synthetic bean of GrimmExtension, which exists once the
        // extension ran in this container, not when the Vauban processor validates the module. There can
        // be two, one frozen when the application compiled through the codegen bundle and one from the
        // start-up run, and the document covers the classes of both (BUG-20261030-05).
        this(config, scannedTypes != null ? ScannedTypes.merge(scannedTypes) : ScannedTypes.empty());
    }

    /** Builds the cache over explicit inputs (tests, no-CDI usage). */
    public GrimmModelCache(GrimmConfig config, ScannedTypes scannedTypes) {
        this.config = Objects.requireNonNullElse(config, GrimmConfig.defaults());
        this.scannedTypes = Objects.requireNonNullElse(scannedTypes, ScannedTypes.empty());
    }

    /** Default constructor for tests / no-CDI usage. */
    public GrimmModelCache() {
        this(GrimmConfig.defaults(), ScannedTypes.empty());
    }

    /**
     * Says where the runtime serves the JAX-RS resources, so that the document gives their URLs (MicroProfile OpenAPI
     * 4.1 §5.4, BUG-20261205-41). Without it they are taken to be under their {@code @ApplicationPath}.
     *
     * @param path gives the path of the server they are under, {@code /} for the root, or nothing when the runtime does
     *             not know; asked once, when the document is built. Too late once it is
     */
    public void servedUnder(Supplier<Optional<String>> path) {
        servedUnder.set(Objects.requireNonNull(path, "path"));
    }

    /**
     * Runs the pipeline and stores the result. Idempotent: subsequent calls are no-ops
     * once the document is set.
     */
    public void initialize(GrimmConfig config, Collection<Class<?>> annotatedTypes) {
        if (document.get() != null) {
            return;
        }
        lock.lock();
        try {
            if (document.get() != null) {
                return;
            }
            document.set(modelBuilder.build(config, annotatedTypes != null ? annotatedTypes : List.of(),
                    servedUnder.get().get().orElse(null)));
        } finally {
            lock.unlock();
        }
    }

    /** Manually inject a pre-built document (test path). */
    public void setDocument(OpenAPI document) {
        lock.lock();
        try {
            this.document.set(document);
        } finally {
            lock.unlock();
        }
    }

    /** Returns the document, built by the first call from the classes and the configuration of the application. */
    public OpenAPI getDocument() {
        if (document.get() == null) {
            initialize(config, scannedTypes.classes());
        }
        return document.get();
    }
}

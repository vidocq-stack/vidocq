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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.vauban.api.ClientProxies;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.ScannedClasses;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;

/**
 * H4 (PLAN.md): the build compatible extension that wires Huygens into a CDI
 * container — the default managed resources as injectable beans, and the
 * {@code @Asynchronous} interceptor. It lives in this engine adapter until the
 * Vidocq runtime extension of Huygens exists (decision D6), and moves to that
 * extension's {@code -codegen} bundle when it is written.
 *
 * <p>The three default resources are synthetic {@code @ApplicationScoped} beans
 * typed by their spec interface, so an application injects them with a plain
 * {@code @Inject}. {@link ClientProxies} lists the three interfaces: Vauban's
 * annotation processor generates their client proxies at build time, and no call
 * ever goes through a runtime {@code java.lang.reflect.Proxy} (workspace rule:
 * no {@code RUNTIME CODE GENERATION FALLBACK} warning).
 *
 * <p>Listed in {@code META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension}
 * for the class path, and in {@code module-info} ({@code provides}) for the module path.
 */
@ClientProxies({ManagedExecutorService.class, ManagedScheduledExecutorService.class, ContextService.class})
public final class HuygensCdiExtension implements BuildCompatibleExtension {

    @Discovery
    public void registerAsynchronousInterceptor(ScannedClasses scanned) {
        // The interceptor ships in this jar: indexing it makes the container apply it
        // to every @Asynchronous method (pattern: MansartTransactionsExtension).
        scanned.add("io.vidocq.huygens.cdi.vauban.HuygensAsynchronousInterceptor");
    }

    @Synthesis
    public void synthesizeDefaultResources(SyntheticComponents components) {
        components.addBean(ManagedExecutorService.class)
                .type(ManagedExecutorService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultManagedExecutorServiceCreator.class)
                .disposeWith(ManagedExecutorServiceDisposer.class);
        components.addBean(ManagedScheduledExecutorService.class)
                .type(ManagedScheduledExecutorService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultManagedScheduledExecutorServiceCreator.class)
                .disposeWith(ManagedScheduledExecutorServiceDisposer.class);
        components.addBean(ContextService.class)
                .type(ContextService.class)
                .scope(ApplicationScoped.class)
                .createWith(DefaultContextServiceCreator.class);
    }
}

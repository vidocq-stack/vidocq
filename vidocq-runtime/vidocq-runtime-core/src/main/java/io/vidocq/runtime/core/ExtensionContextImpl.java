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
package io.vidocq.runtime.core;

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.runtime.spi.DevHandover;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.Suspendable;
import io.vidocq.runtime.spi.VidocqConfiguration;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.StartupReportView;
import jakarta.enterprise.inject.spi.BeanManager;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Implementation of the extension context provided during {@code onStart}.
 *
 * @param container     the built container, which an extension reaches through {@link #engine(Class)} only
 * @param configuration the configuration in its form before 0.6.0
 * @param config        the configuration
 * @param launchMode    the launch mode the bootstrap resolved for this boot
 * @param startupReport the startup report of this boot, read-only: empty until the bootstrap has written it, and
 *                      again once it stops; {@code null} reads as always empty
 * @param suspendables  what a process snapshot must let go of, in start order
 * @param devHandover   the handover store of the reload loop of {@code vidocq:dev}, empty in any other boot; never
 *                      {@code null}
 */
@SuppressWarnings("deprecation")
record ExtensionContextImpl(
        VaubanContainer container,
        VidocqConfiguration configuration,
        VidocqConfig config,
        LaunchMode launchMode,
        Supplier<Optional<StartupReportView>> startupReport,
        List<Suspendable> suspendables,
        Optional<DevHandover> devHandover
) implements ExtensionContext {

    ExtensionContextImpl {
        // The type witness matters: without it an Eclipse (JDT) build types Optional::empty as Optional<Object>.
        suspendables = suspendables == null ? List.of() : List.copyOf(suspendables);
        startupReport = startupReport == null ? Optional::<StartupReportView>empty : startupReport;
    }

    @Override
    public BeanManager beanManager() {
        return container.getBeanManager();
    }

    @Override
    public <E> Optional<E> engine(Class<E> type) {
        return type.isInstance(container) ? Optional.of(type.cast(container)) : Optional.empty();
    }

    ExtensionContextImpl(VaubanContainer container, VidocqConfiguration configuration, VidocqConfig config,
            LaunchMode launchMode, Supplier<Optional<StartupReportView>> startupReport,
            List<Suspendable> suspendables) {
        this(container, configuration, config, launchMode, startupReport, suspendables, Optional.empty());
    }

    ExtensionContextImpl(VaubanContainer container, VidocqConfiguration configuration, VidocqConfig config,
            LaunchMode launchMode, Supplier<Optional<StartupReportView>> startupReport) {
        this(container, configuration, config, launchMode, startupReport, List.of());
    }
}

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
package io.vidocq.runtime.spi;

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.StartupReportView;
import jakarta.enterprise.inject.spi.BeanManager;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Context provided to extensions during the {@link VidocqExtension#onStart} phase.
 *
 * <p>Provides access to the CDI container and configuration.</p>
 */
public interface ExtensionContext {

    /**
     * The initialized Vauban CDI container.
     */
    VaubanContainer container();

    /**
     * The configuration of the application, in its form before 0.6.0.
     *
     * @deprecated read {@link #config()}
     */
    @Deprecated(since = "0.6.0")
    @SuppressWarnings("java:S1133") // goes with VidocqConfiguration, once no extension outside this repository reads it
    default VidocqConfiguration configuration() {
        VidocqConfig config = config();
        return new VidocqConfiguration() {
            @Override
            public Optional<String> property(String key) {
                return config.getValue(key);
            }

            @Override
            public Iterable<String> propertyNames() {
                return config.getPropertyNames();
            }
        };
    }

    /**
     * The configuration of the application: MicroProfile Config's, read without depending on MicroProfile.
     */
    VidocqConfig config();

    /**
     * Shortcut to the CDI {@link BeanManager}.
     */
    default BeanManager beanManager() {
        return container().getBeanManager();
    }

    /**
     * How this JVM was launched, as Vidocq resolved it for this boot: what an extension reads to
     * offer what only makes sense in development, rather than guessing from {@code vidocq.profile}.
     *
     * <p>The context Vidocq passes to {@link VidocqExtension#onStart} returns the resolved mode; this
     * default, {@link LaunchMode#PROD}, only answers for contexts that do not know it, such as a
     * test double written before this method existed.
     *
     * @return the launch mode, never {@code null}
     */
    default LaunchMode launchMode() {
        return LaunchMode.PROD;
    }

    /**
     * The startup report of this boot, read-only, for an extension that shows it, such as the dev
     * console.
     *
     * <p>Vidocq writes the report after every {@link VidocqExtension#onStart}, so the view is empty until
     * then, {@code onStart} included, and again once Vidocq has stopped: an extension keeps the supplier
     * and asks it when it needs the report, on a request for instance. The supplier may be asked from any
     * thread.
     *
     * <p>The context Vidocq passes to {@link VidocqExtension#onStart} answers the report of its boot; this
     * default always answers empty, for contexts that have no report, such as a test double written
     * before this method existed.
     *
     * @return the supplier of the view, never {@code null}
     */
    default Supplier<Optional<StartupReportView>> startupReport() {
        // The type witness matters: without it an Eclipse (JDT) build typed Optional::empty as Optional<Object>.
        return Optional::<StartupReportView>empty;
    }

    /**
     * What a process snapshot must let go of in this boot, in start order: the extensions that are
     * {@link Suspendable}, with the runtime's own (the application layer, and the application's
     * {@link io.vidocq.runtime.spi.event.Checkpoint} and {@link io.vidocq.runtime.spi.event.Restore} events at
     * {@link Suspendable#APPLICATION_PRIORITY}).
     *
     * <p>The context Vidocq passes to {@link VidocqExtension#onStart} answers them all; this default
     * answers none, for contexts that do not know, such as a test double.
     *
     * @return the suspendables, in start order; never {@code null}
     */
    default List<Suspendable> suspendables() {
        return List.of();
    }

    /**
     * The store through which this boot's extensions hand state to the next boot of the same JVM, during an in-JVM
     * swap of {@code vidocq:dev}.
     *
     * <p>Only {@code vidocq:dev} provides it. An extension must work unchanged when it is empty, as it always is in a
     * packaged application, a test or an embedding; this default always answers empty.
     *
     * @return the store, or empty outside the reload loop of {@code vidocq:dev}
     */
    default Optional<DevHandover> devHandover() {
        return Optional.empty();
    }
}

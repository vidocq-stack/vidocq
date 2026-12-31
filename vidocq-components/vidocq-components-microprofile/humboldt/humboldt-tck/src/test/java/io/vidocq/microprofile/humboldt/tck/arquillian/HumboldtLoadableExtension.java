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
package io.vidocq.microprofile.humboldt.tck.arquillian;

import org.jboss.arquillian.container.spi.client.container.DeployableContainer;
import org.jboss.arquillian.core.spi.LoadableExtension;
import org.jboss.arquillian.test.spi.TestEnricher;

/**
 * Arquillian entry point — registers {@link HumboldtDeployableContainer}
 * through the {@code META-INF/services/org.jboss.arquillian.core.spi.LoadableExtension} mechanism.
 *
 * <p>When a test starts, Arquillian scans the classpath for
 * {@link LoadableExtension} through {@link java.util.ServiceLoader}, instantiates each
 * extension, and calls {@link #register(ExtensionBuilder)} to collect the
 * services it provides (containers, enrichers, protocols, etc.).</p>
 */
public class HumboldtLoadableExtension implements LoadableExtension {

    @Override
    public void register(ExtensionBuilder builder) {
        builder.service(DeployableContainer.class, HumboldtDeployableContainer.class);
        builder.service(TestEnricher.class, HumboldtCdiEnricher.class);
    }
}

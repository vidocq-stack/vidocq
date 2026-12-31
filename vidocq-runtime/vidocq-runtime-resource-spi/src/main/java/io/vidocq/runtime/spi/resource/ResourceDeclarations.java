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
package io.vidocq.runtime.spi.resource;

import java.util.List;

/**
 * The resource definitions an application declares through a descriptor, found by the runtime through the
 * {@link java.util.ServiceLoader}. The first descriptor is {@code web.xml}: a runtime extension that reads it
 * implements this interface and registers itself with a {@code provides} clause. The definitions it returns are
 * merged with those of the {@link ResourceDefinitionFile}, a declared definition replacing a file one of the same
 * name.
 */
public interface ResourceDeclarations {

    /**
     * The resource definitions this descriptor declares for the application.
     *
     * @param application the application class loader, or {@code null} when there is no application to inspect
     * @return the definitions declared, never {@code null}
     */
    List<ResourceDefinition> declared(ClassLoader application);
}
